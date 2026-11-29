package jp.co.translacat.novel.application;

import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.NovelProblem;
import jp.co.translacat.novel.domain.SentenceSegmenter;
import jp.co.translacat.novel.domain.SourceEpisode;
import jp.co.translacat.novel.domain.SourceText;
import jp.co.translacat.novel.infrastructure.persistence.NovelAudioAssetStore;
import jp.co.translacat.novel.infrastructure.persistence.NovelAudioAssetStore.Asset;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** 명시 재생과 관리자 사전 준비를 동일한 BE DB/R2 음성 자산으로 연결한다. */
@Service
public class NovelAudioService {
    public static final String POLICY_VERSION = "pronunciation-plain-v1-marin-normal";
    public static final String FISH_MODEL = "drama-3";
    private static final String QWEN_MODEL = "qwen3-tts-0.6b-base-int4";
    private static final String JAPANESE = "ja";
    private static final int MAX_AUDIO_BYTES = 5_000_000;
    private static final long LEASE_MILLIS = 60_000;

    private final NovelRepository store;
    private final NovelQueryService query;
    private final NovelPorts.Ai ai;
    private final FairAiScheduler scheduler;
    private final NovelAudioAssetStore assets;
    private final NovelAudioObjectStore objects;
    private final Path spoolRoot;
    private final Semaphore synthesisSlots = new Semaphore(2);
    private final Semaphore waitingSlots = new Semaphore(8);
    private final ConcurrentHashMap<String, CompletableFuture<Obtained>> pending = new ConcurrentHashMap<>();

    public NovelAudioService(NovelRepository store, NovelQueryService query, NovelPorts.Ai ai,
            FairAiScheduler scheduler, NovelAudioAssetStore assets, NovelAudioObjectStore objects,
            @Value("${novel.audio.spool-dir:./data/novel-audio-spool}") String spoolDirectory) {
        this.store = store;
        this.query = query;
        this.ai = ai;
        this.scheduler = scheduler;
        this.assets = assets;
        this.objects = objects;
        this.spoolRoot = Path.of(spoolDirectory).toAbsolutePath().normalize();
    }

    public record Audio(String revision, String segmentId, String language, int partIndex, int partCount,
            String audioBase64, String contentType, Double durationSeconds, String provider, String model,
            String audioPolicyVersion, String traceId, String cacheDisposition, Map<String, Object> timings) {}

    public record PreparedPlan(String revision, List<PreparedPart> parts, boolean published) {}
    public record PreparedPart(String segmentId, int partIndex, String text, String textSha256, String identity,
            boolean ready) {}
    public record PreparedUpload(String revision, String segmentId, int partIndex, String voice, String textSha256,
            String audioBase64, String contentType) {
        public PreparedUpload(String revision, String segmentId, int partIndex, String voice, String textSha256,
                String audioBase64) {
            this(revision, segmentId, partIndex, voice, textSha256, audioBase64, null);
        }
    }
    public record PreparedResult(String identity, String cacheDisposition) {}

    private record Obtained(Asset asset, byte[] bytes, String disposition) {}
    private record InputPart(String text, String hash, String identity) {}
    private record VoiceProfile(String voice, String provider, String model, String policy, String version) {}
    private record Persisted(Obtained value, NovelProblem failure) {
        Obtained requireValue() {
            if (failure != null)
                throw failure;
            return value;
        }
    }

    public Audio synthesize(
            EpisodeKey key, long actor, String revision, String segmentId, String language, int partIndex) {
        return synthesize(key, actor, revision, segmentId, language, partIndex, "ko");
    }

    public Audio synthesize(EpisodeKey key, long actor, String revision, String segmentId, String language,
            int partIndex, String targetLanguage) {
        return synthesize(key, actor, revision, segmentId, language, partIndex, targetLanguage, "marin");
    }

    /** 세그먼트와 보이스에 해당하는 오디오를 R2에서 재사용하거나 명시 요청으로 합성한다. */
    public Audio synthesize(EpisodeKey key, long actor, String revision, String segmentId, String language,
            int partIndex, String targetLanguage, String voice) {
        assets.withActiveActor(actor, () -> null);
        String target = jp.co.translacat.novel.domain.NovelTargetLanguage.normalize(targetLanguage);
        long started = System.nanoTime();
        String traceId = RequestTrace.idOrNew();

        // 현재 원문과 actor의 확정 번역만 낭독 대상으로 삼는다. 목록·제목은 이 경로가 없다.
        SourceEpisode source = query.requireCurrentRevision(key, revision);
        SourceEpisode.Segment segment = source.segments()
                                                .stream()
                                                .filter(item -> item.id().equals(segmentId))
                                                .findFirst()
                                                .orElseThrow(() -> new NovelProblem("SEGMENT_NOT_FOUND", 404));
        String translationKey = null;
        String text;
        if ("ja".equals(language)) {
            text = segment.plainJa();
        } else if (java.util.Set.of("ko", "en").contains(language) && target.equals(language)) {
            var glossary = store.glossary(key, actor, target);
            String legacy = query.cacheKey(key, source, actor, glossary.version(), query.resolve(source), target);
            NovelRepository.Job job;
            if (query.selectionEnabled(glossary)) {
                job = query.existingTranslation(key, source, actor, glossary, legacy, target);
            } else {
                // 기존 음성은 공유 결과를 먼저 연결하고 저장된 작업을 다시 읽는다.
                query.share(key, source, actor, glossary.version(), target, store.byCache(legacy).orElse(null));
                job = store.byCache(legacy).orElse(null);
            }
            if (job == null || !job.results().containsKey(segmentId)) {
                throw new NovelProblem("TRANSLATION_NOT_READY", 409);
            }
            translationKey = job.cacheKey();
            text = job.results().get(segmentId);
        } else {
            throw new NovelProblem("AUDIO_LANGUAGE_INVALID", 400);
        }
        List<String> parts = speechParts(text);
        if (partIndex < 0 || partIndex >= parts.size())
            throw new NovelProblem("AUDIO_PART_INVALID", 400);

        // 회차 revision·재생 속도는 음성을 바꾸지 않는다. 동일 actor의 바뀌지 않은 문장은 재사용한다.
        VoiceProfile profile = resolveVoice(voice, language);
        InputPart input = identify(key, actor, language, partIndex, parts.get(partIndex), profile);
        Obtained result;
        if ("qwen".equals(profile.provider())) {
            var shared = identifyShared(key, partIndex, input.text(), profile);
            result = assets.sharedPublished(key.value(), source.revision(), profile.voice())
                    ? preparedIfPresent(shared.identity()) : null;
            if (result == null) {
                result = preparedOnly(input.identity());
            }
        } else {
            result = getOrCreate(input.identity(), key.value(), actor, language, partIndex, input.text(), input.hash(),
                    traceId, profile);
        }
        if (result.asset().actor() != NovelAudioAssetStore.SHARED_AUDIO_OWNER) {
            assets.link(key.value(), revision, actor, segmentId, language, partIndex, result.asset().id(), translationKey);
        }

        return new Audio(revision, segmentId, language, partIndex, parts.size(),
                Base64.getEncoder().encodeToString(result.bytes()), result.asset().contentType(),
                result.asset().duration(), profile.provider(), result.asset().model(),
                profile.policy() + "|" + profile.model(),
                traceId, result.disposition(), Map.of("requestMs", RequestTrace.elapsed(started)));
    }

    /** 해당 회차의 일본어 본문을 재생 순서와 동일한 단위로 반환한다. */
    public PreparedPlan preparationPlan(EpisodeKey key, long actor, String voice) {
        return preparationPlan(key, actor, voice, null);
    }

    /** 준비 형식에 맞는 공유 또는 개인 자산의 현재 보유 여부를 반환한다. */
    public PreparedPlan preparationPlan(EpisodeKey key, long actor, String voice, String contentType) {
        VoiceProfile profile = preparedProfile(voice, JAPANESE);
        boolean shared = sharedPreparedFormat(contentType);
        assets.withActiveActor(actor, () -> null);
        SourceEpisode source = query.source(key);

        List<PreparedPart> plan = new ArrayList<>();
        for (var segment : source.segments()) {
            if (SourceText.isBlank(segment.plainJa())) {
                continue;
            }
            List<String> parts = speechParts(segment.plainJa());
            for (int index = 0; index < parts.size(); index++) {
                String text = parts.get(index);
                InputPart part = shared ? identifyShared(key, index, text, profile)
                        : identify(key, actor, JAPANESE, index, text, profile);
                boolean ready = assets.find(part.identity()).filter(asset -> "READY".equals(asset.state())).isPresent();
                plan.add(new PreparedPart(segment.id(), index, part.text(), part.hash(), part.identity(), ready));
            }
        }
        boolean published = shared && assets.sharedPublished(key.value(), source.revision(), voice);
        return new PreparedPlan(source.revision(), List.copyOf(plan), published);
    }

    /** 모든 일본어 음성 조각의 R2 저장을 검증한 회차만 공유 재생으로 공개한다. */
    public void publishPrepared(EpisodeKey key, long actor, String revision, String voice) {
        assets.withActiveActor(actor, () -> null);
        VoiceProfile profile = preparedProfile(voice, JAPANESE);
        SourceEpisode source = query.requireCurrentRevision(key, revision);
        if (assets.sharedPublished(key.value(), revision, voice)) {
            return;
        }

        // 문장마다 필요한 part를 확인하되, 동일한 음성 조각은 한 번만 검증한다.
        var checked = new java.util.HashSet<String>();
        for (var segment : source.segments()) {
            if (SourceText.isBlank(segment.plainJa())) {
                continue;
            }
            List<String> parts = speechParts(segment.plainJa());
            for (int index = 0; index < parts.size(); index++) {
                String identity = identifyShared(key, index, parts.get(index), profile).identity();
                if (checked.add(identity)) {
                    verifyPreparedObject(identity);
                }
            }
        }
        if (checked.isEmpty()) {
            throw new NovelProblem("NOVEL_QWEN_AUDIO_NOT_PREPARED", 409);
        }

        // R2 조회 중 원문 버전이 바뀌면 이전 버전의 완료 응답을 확정하지 않는다.
        query.requireCurrentRevision(key, revision);
        assets.publishShared(key.value(), revision, voice);
    }

    // 저장된 크기·체크섬·미디어 유형을 확인하고, 사라진 조각은 재제출 대상으로 되돌린다.
    private void verifyPreparedObject(String identity) {
        var asset = assets.find(identity).filter(row -> "READY".equals(row.state()))
                .orElseThrow(() -> new NovelProblem("NOVEL_QWEN_AUDIO_NOT_PREPARED", 409));
        try {
            verifyObject(asset);
        } catch (NovelAudioObjectStore.Missing missing) {
            assets.missing(asset);
            throw new NovelProblem("NOVEL_QWEN_AUDIO_NOT_PREPARED", 409);
        }
    }

    /** 현재 원문과 일치하는 Qwen 음성을 기존 음성 저장·복구 경로에 제출한다. */
    public PreparedResult savePrepared(EpisodeKey key, long actor, PreparedUpload upload) {
        VoiceProfile profile = preparedProfile(upload.voice(), JAPANESE);
        boolean shared = sharedPreparedFormat(upload.contentType());
        assets.withActiveActor(actor, () -> null);
        SourceEpisode source = query.requireCurrentRevision(key, upload.revision());
        var segment = source.segments().stream().filter(item -> item.id().equals(upload.segmentId())).findFirst()
                .orElseThrow(() -> new NovelProblem("SEGMENT_NOT_FOUND", 404));
        List<String> parts = speechParts(segment.plainJa());
        if (upload.partIndex() < 0 || upload.partIndex() >= parts.size()) {
            throw new NovelProblem("AUDIO_PART_INVALID", 400);
        }
        String text = parts.get(upload.partIndex());
        var input = shared ? identifyShared(key, upload.partIndex(), text, profile)
                : identify(key, actor, JAPANESE, upload.partIndex(), text, profile);
        if (!input.hash().equals(upload.textSha256())) {
            throw new NovelProblem("AUDIO_PREPARATION_TEXT_CHANGED", 409);
        }

        // 플레이어와 동일한 키를 사용한다. 완료된 제출은 기존 바이트를 유지하며 진행 중 소유자를 보호한다.
        Obtained result = preparedIfPresent(input.identity());
        if (result == null) {
            var speech = shared ? preparedOpus(upload.audioBase64(), profile) : preparedWave(upload.audioBase64(), profile);
            var claim = shared
                    ? assets.claimSharedOpus(input.identity(), key.value(), upload.partIndex(), input.hash(),
                            profile.model(), profile.policy(), LEASE_MILLIS, profile.voice())
                    : assets.claimPrepared(input.identity(), key.value(), actor, upload.partIndex(), input.hash(),
                            profile.model(), profile.policy(), LEASE_MILLIS, profile.voice());
            if (!claim.owner()) {
                result = preparedOnly(input.identity());
            } else if ("UPLOADING".equals(claim.asset().state())) {
                result = recoverUpload(claim.asset());
            } else {
                result = persistGenerated(claim.asset(), speech);
            }
        }
        if (!shared) {
            assets.link(key.value(), upload.revision(), actor, segment.id(), JAPANESE, upload.partIndex(),
                    result.asset().id(), null);
        }
        return new PreparedResult(input.identity(), result.disposition());
    }

    // 플랫폼·회차, 사용자, 원문과 모델 정책을 동일하게 묶어 준비와 재생의 캐시 키를 고정한다.
    private static InputPart identify(EpisodeKey key, long actor, String language, int partIndex, String spoken,
            VoiceProfile profile) {
        String textHash = SentenceSegmenter.hash(spoken);
        String identity = SentenceSegmenter.hash(String.join("|", key.value(), Long.toString(actor), language,
                Integer.toString(partIndex), textHash, profile.policy(), profile.model(), "wav"));
        return new InputPart(spoken, textHash, identity);
    }

    // 공개용 원문 음성은 작품·회차·원문과 보이스 정책으로 식별해 계정 사이에서 재사용한다.
    private static InputPart identifyShared(EpisodeKey key, int partIndex, String spoken, VoiceProfile profile) {
        String textHash = SentenceSegmenter.hash(spoken);
        String identity = SentenceSegmenter.hash(String.join("|", key.value(), "shared-audio", JAPANESE,
                Integer.toString(partIndex), textHash, profile.policy(), profile.model(), "opus-24k-v1"));
        return new InputPart(spoken, textHash, identity);
    }

    // 준비 음성 재생은 R2 읽기만 수행한다. 404는 다음 준비 작업에서만 다시 쓸 수 있도록 기록한다.
    private Obtained preparedOnly(String identity) {
        Obtained result = preparedIfPresent(identity);
        if (result == null) {
            throw new NovelProblem("NOVEL_QWEN_AUDIO_NOT_PREPARED", 409);
        }
        return result;
    }

    // 준비된 자산만 읽는다. R2 404는 저장 복구 대상으로 기록하고, 저장소 장애는 호출자에게 전달한다.
    private Obtained preparedIfPresent(String identity) {
        var asset = assets.find(identity).filter(row -> "READY".equals(row.state())).orElse(null);
        return asset == null ? null : readIfPresent(asset);
    }

    // 기존 요청에서 생략한 형식은 개인 WAV로 처리하며, 공개 준비에는 검증된 Ogg 형식만 허용한다.
    private static boolean sharedPreparedFormat(String contentType) {
        if (contentType == null || "audio/wav".equals(contentType)) {
            return false;
        }
        if (NovelPreparedOpus.CONTENT_TYPE.equals(contentType)) {
            return true;
        }
        throw new NovelProblem("AUDIO_PREPARATION_FORMAT_INVALID", 422);
    }

    // 공개 음성의 길이는 제출자의 값 대신 파일의 Ogg 샘플 위치에서 계산한다.
    private static NovelPorts.Speech preparedOpus(String base64, VoiceProfile profile) {
        try {
            if (base64 == null || base64.length() > 6_700_000) {
                throw new IllegalArgumentException("Opus size");
            }
            byte[] bytes = Base64.getDecoder().decode(base64);
            if (bytes.length > MAX_AUDIO_BYTES) {
                throw new IllegalArgumentException("Opus size");
            }
            return new NovelPorts.Speech(base64, NovelPreparedOpus.CONTENT_TYPE, NovelPreparedOpus.duration(bytes),
                    profile.provider(), profile.model());
        } catch (IllegalArgumentException failure) {
            throw new NovelProblem("AUDIO_PREPARATION_OPUS_INVALID", 422);
        }
    }

    private Obtained readIfPresent(Asset asset) {
        try {
            return read(asset, "HIT");
        } catch (NovelAudioObjectStore.Missing missing) {
            assets.missing(asset);
            return null;
        }
    }

    // 파일 헤더와 PCM 프레임을 모두 확인하고 실제 파일에서 재생 시간을 계산한다.
    private static NovelPorts.Speech preparedWave(String base64, VoiceProfile profile) {
        try {
            if (base64 == null || base64.length() > 6_700_000) {
                throw new IllegalArgumentException("WAV size");
            }
            var payload = new NovelPorts.Speech(base64, "audio/wav", null, profile.provider(), profile.model());
            byte[] bytes = decode(payload);
            try (var wave = AudioSystem.getAudioInputStream(new ByteArrayInputStream(bytes))) {
                AudioFormat format = wave.getFormat();
                long frames = wave.getFrameLength();
                if (!AudioFormat.Encoding.PCM_SIGNED.equals(format.getEncoding()) || format.getChannels() != 1
                        || format.getSampleSizeInBits() != 16 || format.getSampleRate() != 24000 || format.isBigEndian()
                        || frames <= 0 || frames > MAX_AUDIO_BYTES / 2
                        || wave.readAllBytes().length != frames * 2) {
                    throw new IllegalArgumentException("WAV format");
                }
                return new NovelPorts.Speech(base64, "audio/wav", frames / 24000.0, profile.provider(), profile.model());
            }
        } catch (Exception failure) {
            throw new NovelProblem("AUDIO_PREPARATION_WAV_INVALID", 422);
        }
    }

    // 두 보이스는 CPU Qwen 샘플과 같은 버전의 준비 음성에만 대응한다.
    private static VoiceProfile preparedProfile(String voice, String language) {
        if (!"qwen-prepared-01".equals(voice) && !"qwen-prepared-02".equals(voice)) {
            throw new NovelProblem("NOVEL_AUDIO_VOICE_INVALID", 400);
        }
        if (!JAPANESE.equals(language)) {
            throw new NovelProblem("NOVEL_AUDIO_VOICE_LANGUAGE_INVALID", 400);
        }
        return new VoiceProfile(voice, "qwen", QWEN_MODEL, voice + "-v1", null);
    }

    // Fish 원문 보이스는 제공자가 돌려준 프리셋 버전을 캐시 키에 포함한다.
    private VoiceProfile resolveVoice(String voice, String language) {
        if (voice != null && voice.startsWith("qwen-prepared-")) {
            return preparedProfile(voice, language);
        }
        if ("fish-audio-01".equals(voice) || "fish-audio-02".equals(voice)) {
            if (!"ja".equals(language)) {
                throw new NovelProblem("NOVEL_AUDIO_VOICE_LANGUAGE_INVALID", 400);
            }
            String version = ai.fishSpeechProfile(voice);
            if (version == null || !version.matches("[a-f0-9]{32}")) {
                throw new NovelProblem("NOVEL_VOICE_UNAVAILABLE", 503);
            }
            return new VoiceProfile(voice, "fish", FISH_MODEL, voice + "-" + version, version);
        }
        if (!"marin".equals(voice) && !"cedar".equals(voice)) {
            throw new NovelProblem("NOVEL_AUDIO_VOICE_INVALID", 400);
        }
        String policy = "cedar".equals(voice) ? "pronunciation-plain-v1-cedar-normal" : POLICY_VERSION;
        return new VoiceProfile(voice, "openai", ai.speechModel(), policy, null);
    }

    private Obtained getOrCreate(String identity, String sourceKey, long actor, String language, int partIndex,
            String spoken, String textHash, String traceId, VoiceProfile profile) {
        // DB/R2 READY는 프로세스 cache보다 우선한다. 404만 현재 클릭의 재생성 대상으로 바꾼다.
        Asset current = assets.find(identity).orElse(null);
        if (current != null && "READY".equals(current.state())) {
            try {
                return read(current, "HIT");
            } catch (NovelAudioObjectStore.Missing missing) {
                assets.missing(current);
            }
        }

        CompletableFuture<Obtained> future = new CompletableFuture<>();
        CompletableFuture<Obtained> other = pending.putIfAbsent(identity, future);
        if (other != null) {
            // 동일 음성 클릭도 대기 중인 BE 요청 수를 제한한다. 소유자의 합성 슬롯과 별도로 센다.
            if (!waitingSlots.tryAcquire())
                throw new NovelProblem("AUDIO_QUEUE_FULL", 429, true, 1000);
            try {
                Obtained shared = other.get(31, TimeUnit.SECONDS);
                return new Obtained(shared.asset(), shared.bytes(), "COALESCED");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new NovelProblem("AUDIO_INTERRUPTED", 503);
            } catch (Exception failure) {
                if (failure.getCause() instanceof NovelProblem problem)
                    throw problem;
                throw new NovelProblem("AUDIO_GENERATION_FAILED", 502);
            } finally {
                waitingSlots.release();
            }
        }

        try {
            Obtained obtained = ownedOrWait(identity, sourceKey, actor, language, partIndex, spoken, textHash,
                    traceId, profile);
            future.complete(obtained);
            return obtained;
        } catch (RuntimeException failure) {
            future.completeExceptionally(failure);
            throw failure;
        } finally {
            pending.remove(identity, future);
        }
    }

    private Obtained ownedOrWait(String identity, String sourceKey, long actor, String language, int partIndex,
            String spoken, String textHash, String traceId, VoiceProfile profile) {
        var claim = assets.claim(identity, sourceKey, actor, language, partIndex, textHash, profile.model(),
                profile.policy(), LEASE_MILLIS);
        Asset asset = claim.asset();
        if (!claim.owner()) {
            if ("READY".equals(asset.state()))
                return read(asset, "HIT");
            if ("UNCERTAIN".equals(asset.state()))
                throw new NovelProblem("AUDIO_OUTCOME_UNCERTAIN", 409);
            return waitForOwner(identity);
        }
        if ("UPLOADING".equals(asset.state()))
            return recoverUpload(asset);
        return generate(asset, spoken, language, traceId, profile);
    }

    private Obtained waitForOwner(String identity) {
        if (!waitingSlots.tryAcquire())
            throw new NovelProblem("AUDIO_QUEUE_FULL", 429, true, 1000);
        try {
            for (int i = 0; i < 150; i++) {
                Asset current = assets.find(identity).orElseThrow();
                if ("READY".equals(current.state()))
                    return read(current, "COALESCED");
                if ("UNCERTAIN".equals(current.state()) || "UPLOAD_FAILED".equals(current.state())) {
                    throw new NovelProblem("AUDIO_GENERATION_FAILED", 503, true, 1000);
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new NovelProblem("AUDIO_INTERRUPTED", 503);
                }
            }
            throw new NovelProblem("AUDIO_TIMEOUT", 504, true, 1000);
        } finally {
            waitingSlots.release();
        }
    }

    // 스케줄러의 즉시 슬롯을 얻은 경우에만 선택된 보이스를 외부로 전달한다.
    private Obtained generate(Asset owner, String spoken, String language, String traceId, VoiceProfile profile) {
        if (!synthesisSlots.tryAcquire()) {
            assets.abandon(owner);
            throw new NovelProblem("AUDIO_QUEUE_FULL", 429, true, 1000);
        }
        boolean providerStarted = false;
        try {
            // DB lease와 짧은 쓰기 트랜잭션만 사용하며 유료 AI 호출 동안 connection을 잡지 않는다.
            var running = scheduler.submitImmediate("audio", 2, System.nanoTime() + TimeUnit.SECONDS.toNanos(30),
                    ignored
                    -> {},
                    () -> {
                        String call = UUID.randomUUID().toString();
                        if (profile.version() != null) {
                            return ai.synthesizeFish(traceId, call, spoken, 30_000, profile.voice(), profile.version());
                        }
                        return "marin".equals(profile.voice())
                                ? ai.synthesize(traceId, call, spoken, language, 30_000)
                                : ai.synthesize(traceId, call, spoken, language, 30_000, profile.voice());
                    });
            providerStarted = true;
            NovelPorts.Speech speech;
            try {
                speech = running.get(30, TimeUnit.SECONDS);
            } catch (Exception failure) {
                running.cancel(true);
                if (failure instanceof InterruptedException)
                    Thread.currentThread().interrupt();
                throw new NovelProblem("AUDIO_GENERATION_FAILED", 502);
            }
            return persistGenerated(owner, speech);
        } catch (NovelProblem failure) {
            if (assets.find(owner.identity()).map(Asset::state).filter("GENERATING" ::equals).isPresent()) {
                if (providerStarted)
                    assets.failed(owner, "UNCERTAIN");
                else
                    assets.abandon(owner);
            }
            throw failure;
        } catch (Exception failure) {
            if (assets.find(owner.identity()).map(Asset::state).filter("GENERATING" ::equals).isPresent()) {
                if (providerStarted)
                    assets.failed(owner, "UNCERTAIN");
                else
                    assets.abandon(owner);
            }
            throw new NovelProblem("AUDIO_GENERATION_FAILED", 502);
        } finally {
            synthesisSlots.release();
        }
    }

    private Obtained persistGenerated(Asset owner, NovelPorts.Speech speech) {
        // provider 응답을 받은 뒤에만 사용자 잠금을 얻는다. spool/객체/READY 확정은 삭제 접수와 직렬화한다.
        return assets
                .withAssetOwner(owner.actor(),
                        () -> {
                            try {
                                byte[] bytes = owner.actor() == NovelAudioAssetStore.SHARED_AUDIO_OWNER
                                        ? Base64.getDecoder().decode(speech.audioBase64()) : decode(speech);
                                String checksum =
                                        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                                String objectKey = objectKey(owner);
                                Path spool = spool(owner);

                                // 합성된 동일 바이트를 디스크에 먼저 고정해 업로드 실패 시 provider를 반복하지 않는다.
                                reserveSpool(bytes.length);
                                Files.write(spool, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                                Asset uploading = assets.uploading(owner, objectKey, checksum, bytes.length,
                                        speech.contentType(), speech.durationSeconds(), LEASE_MILLIS);
                                boolean verifiedByPut;
                                try {
                                    String etag = putWithDurableIntent(uploading, spool);
                                    verifiedByPut = matchesSinglePutEtag(etag, bytes);
                                    if (!verifiedByPut) {
                                        verifyObject(uploading);
                                    }
                                } catch (RuntimeException failure) {
                                    assets.failed(uploading, "UPLOAD_FAILED");
                                    throw failure;
                                }

                                // PUT이 같은 바이트를 확정했으면 READY를 저장한 뒤 이미 보유한 음성을 사용한다.
                                assets.ready(uploading);
                                Files.deleteIfExists(spool);
                                Asset ready = assets.find(owner.identity()).orElseThrow();
                                Obtained result = verifiedByPut ? new Obtained(ready, bytes, "MISS") : read(ready, "MISS");
                                return new Persisted(result, null);
                            } catch (NovelProblem failure) {
                                // 저장 실패 상태를 commit한 뒤 호출자에게 오류를 돌려 같은 바이트의 업로드 복구를 유지한다.
                                return new Persisted(null, failure);
                            } catch (org.springframework.dao.DataAccessException failure) {
                                throw failure;
                            } catch (Exception failure) {
                                return new Persisted(
                                        null, new NovelProblem("AUDIO_STORAGE_UNAVAILABLE", 503, true, 1000));
                            }
                        })
                .requireValue();
    }

    private Obtained recoverUpload(Asset owner) {
        return assets
                .withAssetOwner(owner.actor(),
                        () -> {
                            Path spool = spool(owner);
                            try {
                                // DB 확정 실패 뒤 R2 객체가 이미 있다면 HEAD의 크기/실제 저장 checksum으로 같은 자산을 확정한다.
                                try {
                                    verifyObject(owner);
                                } catch (NovelAudioObjectStore.Missing missing) {
                                    if (!Files.isRegularFile(spool) || Files.size(spool) != owner.bytes()
                                            || !checksum(Files.readAllBytes(spool)).equals(owner.checksum())) {
                                        assets.failed(owner, "UNCERTAIN");
                                        throw new NovelProblem("AUDIO_BYTES_UNAVAILABLE", 409);
                                    }
                                    putWithDurableIntent(owner, spool);
                                    verifyObject(owner);
                                }
                                assets.ready(owner);
                                Files.deleteIfExists(spool);
                                return new Persisted(
                                        read(assets.find(owner.identity()).orElseThrow(), "RECOVERED"), null);
                            } catch (NovelProblem failure) {
                                return new Persisted(null, failure);
                            } catch (org.springframework.dao.DataAccessException failure) {
                                throw failure;
                            } catch (Exception failure) {
                                return new Persisted(
                                        null, new NovelProblem("AUDIO_STORAGE_UNAVAILABLE", 503, true, 1000));
                            }
                        })
                .requireValue();
    }

    private void verifyObject(Asset asset) {
        var info = objects.head(asset.objectKey());
        if (asset.bytes() == null || info.bytes() != asset.bytes() || !asset.checksum().equals(info.sha256())
                || !asset.contentType().equals(info.contentType())) {
            throw new NovelProblem("AUDIO_OBJECT_INVALID", 502);
        }
    }

    // 객체 쓰기 의도를 확정한 뒤 저장소가 실제로 반환한 ETag를 전달한다.
    private String putWithDurableIntent(Asset asset, Path spool) {
        assets.beginObjectWrite(asset);
        String etag;
        try {
            etag = objects.putAndGetEtag(asset.objectKey(), spool, asset.contentType(), asset.bytes(), asset.checksum());
        } catch (RuntimeException failure) {
            assets.finishObjectWrite(asset, false);
            throw failure;
        }
        // 성공 응답이 확정된 시도만 종료한다. timeout·프로세스 중단 의도는 삭제 완료 판정을 막는다.
        assets.finishObjectWrite(asset, true);
        return etag;
    }

    // 단일 PUT의 MD5 형식만 확인한다. 다른 형식이면 호출자가 기존 HEAD·GET 검증을 수행한다.
    private static boolean matchesSinglePutEtag(String etag, byte[] bytes) {
        if (etag == null) {
            return false;
        }
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
            return digest.equals(etag) || ('"' + digest + '"').equals(etag);
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            return false;
        }
    }

    private Obtained read(Asset asset, String disposition) {
        var data = objects.read(asset.objectKey(), MAX_AUDIO_BYTES);
        if (asset.bytes() == null || data.bytes().length != asset.bytes()
                || !asset.contentType().equals(data.contentType())
                || !asset.checksum().equals(checksum(data.bytes()))) {
            throw new NovelProblem("AUDIO_OBJECT_INVALID", 502);
        }
        return new Obtained(asset, data.bytes(), disposition);
    }

    private Path spool(Asset asset) {
        Path path = spoolRoot.resolve(asset.identity() + "-" + asset.attempts() + extension(asset)).normalize();
        if (!path.startsWith(spoolRoot))
            throw new NovelProblem("AUDIO_SPOOL_INVALID", 503);
        return path;
    }

    private void reserveSpool(int newBytes) throws Exception {
        Files.createDirectories(spoolRoot);
        try (var entries = Files.list(spoolRoot)) {
            var files = entries.filter(Files::isRegularFile).toList();
            long bytes = 0;
            for (Path file : files)
                bytes += Files.size(file);
            if (files.size() >= 128 || bytes + newBytes > 32_000_000L) {
                throw new NovelProblem("AUDIO_SPOOL_FULL", 503);
            }
        }
    }

    private static String objectKey(Asset asset) {
        return "novel/audio/v1/" + asset.identity() + "/" + asset.attempts() + extension(asset);
    }

    // 공유 준비 음성과 기존 개인 음성은 동일한 경로 규칙에 확장자를 포함한다.
    private static String extension(Asset asset) {
        return asset.actor() == NovelAudioAssetStore.SHARED_AUDIO_OWNER ? "." + NovelPreparedOpus.FORMAT : ".wav";
    }

    private static byte[] decode(NovelPorts.Speech speech) {
        try {
            if (!"audio/wav".equals(speech.contentType()) || speech.audioBase64().length() > 6_700_000) {
                throw new NovelProblem("AUDIO_RESPONSE_INVALID", 502);
            }
            byte[] data = Base64.getDecoder().decode(speech.audioBase64());
            if (data.length < 44 || data.length > MAX_AUDIO_BYTES || data[0] != 'R' || data[1] != 'I' || data[2] != 'F'
                    || data[3] != 'F' || data[8] != 'W' || data[9] != 'A' || data[10] != 'V' || data[11] != 'E')
                throw new NovelProblem("AUDIO_RESPONSE_INVALID", 502);
            return data;
        } catch (IllegalArgumentException failure) {
            throw new NovelProblem("AUDIO_RESPONSE_INVALID", 502);
        }
    }

    private static String checksum(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception failure) {
            throw new IllegalStateException("SHA256_UNAVAILABLE");
        }
    }

    public static List<String> speechParts(String text) {
        if (text == null || SourceText.isBlank(text) || text.length() > 12_000) {
            throw new NovelProblem("AUDIO_TEXT_INVALID", 422);
        }
        List<String> parts = new ArrayList<>();
        int start = 0;
        int bytes = 0;
        for (int offset = 0; offset < text.length();) {
            int codepoint = text.codePointAt(offset);
            int size = new String(Character.toChars(codepoint)).getBytes(StandardCharsets.UTF_8).length;
            if (bytes + size > 1200) {
                parts.add(text.substring(start, offset));
                start = offset;
                bytes = 0;
            }
            bytes += size;
            offset += Character.charCount(codepoint);
        }
        parts.add(text.substring(start));
        if (parts.size() > 32)
            throw new NovelProblem("AUDIO_PART_LIMIT", 413);
        return parts;
    }
}
