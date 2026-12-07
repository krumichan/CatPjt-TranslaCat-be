package jp.co.translacat.novel;

import jp.co.translacat.novel.application.*;
import jp.co.translacat.novel.domain.*;
import jp.co.translacat.novel.infrastructure.persistence.NovelAudioAssetStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NovelAudioDurabilityTest {
    @TempDir Path temp;
    private final EpisodeKey key = new EpisodeKey("syosyetu", "n123aa", "1");
    private final NovelRepository translations = mock(NovelRepository.class);
    private final NovelQueryService query = mock(NovelQueryService.class);
    private final NovelPorts.Ai ai = mock(NovelPorts.Ai.class);
    private final MemoryObjects objects = new MemoryObjects();
    private FairAiScheduler scheduler;
    private NovelAudioAssetStore assets;
    private JdbcTemplate jdbc;
    private SourceEpisode source;

    // 테스트 전용 H2에 음성 스키마를 적재하고 가짜 객체 저장소·결정적인 WAV provider와 함께 각 테스트를 시작한다.
    @BeforeEach
    void prepare() {
        // 준비: 실제 SQL 상태 소유권과 가짜 객체 저장소를 사용하고 유료 provider는 관측 가능한 mock으로 둔다.
        var db = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("novel-audio-h2.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        assets = new NovelAudioAssetStore(jdbc);
        scheduler = new FairAiScheduler(2, 8);

        // 스키마와 실행기를 초기화한 뒤 고정된 원문 개정과 보이스 응답을 제공한다.
        source = new SentenceSegmenter().segment(key, "題", List.of("猫。犬。"), null, null);
        when(query.requireCurrentRevision(eq(key), anyString())).thenReturn(source);
        when(ai.speechModel()).thenReturn("gpt-4o-mini-tts-2025-12-15");
        when(ai.synthesize(anyString(), anyString(), anyString(), anyString(), anyLong()))
                .thenReturn(new NovelPorts.Speech(Base64.getEncoder().encodeToString(wavFixture(0)), "audio/wav", 1.0,
                        "openai", "gpt-4o-mini-tts-2025-12-15"));
    }

    // RIFF/WAVE 시그니처를 유지하면서 패딩 길이를 달리해 보이스별 음성 객체를 식별한다.
    private static byte[] wavFixture(int padding) {
        byte[] wav = new byte[44 + padding];
        wav[0] = 'R';
        wav[1] = 'I';
        wav[2] = 'F';
        wav[3] = 'F';
        wav[8] = 'W';
        wav[9] = 'A';
        wav[10] = 'V';
        wav[11] = 'E';
        return wav;
    }

    @AfterEach
    void finish() {
        scheduler.close();
    }

    /** 24 kHz 단일 채널 16비트 PCM 무음 0.1초를 담은 WAV를 만들어 Base64로 반환한다. */
    private static String preparedWave() {
        int frames = 2400;
        ByteBuffer wav = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + frames * 2);
        wav.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1);
        wav.putInt(24000).putInt(48000).putShort((short) 2).putShort((short) 16);

        // RIFF와 fmt 헤더 다음에 실제 PCM 바이트 길이를 기록한다. 초기값 0인 나머지 버퍼가 무음 데이터다.
        wav.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(frames * 2);
        return Base64.getEncoder().encodeToString(wav.array());
    }

    // 첫 문장만 업로드한 원문 계획을 새 서비스가 이어서 읽고, 동일 업로드와 재생이 저장 바이트를 재사용하며 provider를 호출하지 않는지 검증한다.
    @Test
    void preparedOriginalResumesAndPlaysFromDurableAssetsWithoutProviderCalls() {
        // 준비: 원문 계획에서 첫 문장만 저장한 다음 새 서비스로 나머지 작업을 이어간다.
        when(query.source(key)).thenReturn(source);
        var initial = service().preparationPlan(key, 7, "qwen-prepared-01");
        var first = initial.parts().getFirst();
        var upload = new NovelAudioService.PreparedUpload(source.revision(), first.segmentId(), first.partIndex(),
                "qwen-prepared-01", first.textSha256(), preparedWave());
        assertThatThrownBy(() -> service().synthesize(key, 7, source.revision(), first.segmentId(), "ja", 0, "ko",
                                   "qwen-prepared-01"))
                .isInstanceOfSatisfying(NovelProblem.class,
                        error -> assertThat(error.code()).isEqualTo("NOVEL_QWEN_AUDIO_NOT_PREPARED"));
        assertThat(service().savePrepared(key, 7, upload).identity()).isEqualTo(first.identity());

        // 실행: 다시 제출해도 저장 자산은 하나이며 브라우저의 기존 음성 응답으로 읽을 수 있다.
        var resumed = service();
        var plan = resumed.preparationPlan(key, 7, "qwen-prepared-01");
        assertThat(plan.parts()).extracting(NovelAudioService.PreparedPart::ready).containsExactly(true, false);
        assertThat(resumed.savePrepared(key, 7, upload).cacheDisposition()).isEqualTo("HIT");
        var playback = resumed.synthesize(key, 7, source.revision(), first.segmentId(), "ja", 0, "ko",
                "qwen-prepared-01");

        // 검증: 준비된 보이스는 원문에만 적용하며 저장한 바이트를 그대로 읽는다.
        assertThat(playback.provider()).isEqualTo("qwen");
        assertThat(playback.cacheDisposition()).isEqualTo("HIT");
        assertThat(playback.audioBase64()).isEqualTo(upload.audioBase64());
        assertThat(playback.durationSeconds()).isEqualTo(0.1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM novel_audio_asset", Integer.class)).isEqualTo(1);
        verifyNoInteractions(ai);
    }

    // 모든 Opus 조각이 저장된 뒤에만 공개하며, 재시작과 다른 계정에서도 같은 바이트를 외부 합성 없이 재생하는지 검증한다.
    @Test
    void publishesOnlyCompleteSharedOpusAndReusesItAcrossAccounts() throws Exception {
        // 준비: 패딩을 포함한 코드 3 모노 프레임이 있는 24 kbps 무음 파일로 검증한다.
        when(query.source(key)).thenReturn(source);
        byte[] opus;
        try (var fixture = new ClassPathResource("novel-opus-silence-24kbps.ogg").getInputStream()) {
            opus = fixture.readAllBytes();
        }
        String base64 = Base64.getEncoder().encodeToString(opus);
        String voice = "qwen-prepared-01";
        var firstService = service();
        var plan = firstService.preparationPlan(key, 7, voice, "audio/ogg");
        assertThat(plan.published()).isFalse();
        var first = plan.parts().getFirst();
        var second = plan.parts().getLast();
        var firstUpload = new NovelAudioService.PreparedUpload(source.revision(), first.segmentId(),
                first.partIndex(), voice, first.textSha256(), base64, "audio/ogg");
        var secondUpload = new NovelAudioService.PreparedUpload(source.revision(), second.segmentId(),
                second.partIndex(), voice, second.textSha256(), base64, "audio/ogg");

        // 실행: 하나만 저장한 회차는 공개되지 않고, 서비스 재시작 뒤 남은 조각을 올려 공개한다.
        assertThat(firstService.savePrepared(key, 7, firstUpload).identity()).isEqualTo(first.identity());
        assertThatThrownBy(() -> firstService.publishPrepared(key, 7, source.revision(), voice))
                .hasMessage("NOVEL_QWEN_AUDIO_NOT_PREPARED");
        assertThatThrownBy(() -> firstService.synthesize(key, 9, source.revision(), first.segmentId(), "ja", 0,
                "ko", voice)).hasMessage("NOVEL_QWEN_AUDIO_NOT_PREPARED");
        var resumed = service();
        assertThat(resumed.preparationPlan(key, 8, voice, "audio/ogg").parts().getFirst())
                .isEqualTo(new NovelAudioService.PreparedPart(first.segmentId(), first.partIndex(), first.text(),
                        first.textSha256(), first.identity(), true));
        assertThat(resumed.savePrepared(key, 8, firstUpload).cacheDisposition()).isEqualTo("HIT");
        resumed.savePrepared(key, 8, secondUpload);
        resumed.publishPrepared(key, 8, source.revision(), voice);
        resumed.publishPrepared(key, 7, source.revision(), voice);

        // 검증: 다른 계정이 재시작 뒤에도 R2 바이트를 공유하고 개인 목록이나 AI에는 접근하지 않는다.
        var shared = service().synthesize(key, 9, source.revision(), first.segmentId(), "ja", 0, "ko");
        assertThat(shared.contentType()).isEqualTo("audio/ogg");
        assertThat(shared.durationSeconds()).isEqualTo(0.1);
        assertThat(shared.audioBase64()).isEqualTo(base64);
        assertThat(shared.cacheDisposition()).isEqualTo("HIT");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM novel_shared_audio_publication", Integer.class))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM novel_audio_asset WHERE actor_id=0 AND audio_format='ogg'",
                Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM novel_audio_segment_link", Integer.class)).isZero();
        verifyNoInteractions(ai);
    }

    // 영어 재생은 영어 작업에 커밋된 텍스트만 사용하고, 같은 원문에서 한국어와 영속 객체·링크를 구분하는지 검증한다.
    @Test
    void englishSpeechReadsOnlyEnglishCommittedTextAndHasSeparateDurableIdentity() {
        // 준비: 같은 원문에 영어와 한국어 작업을 따로 저장한 계약을 가짜 번역 저장소로 고정한다.
        String segment = source.segments().getFirst().id();
        when(translations.glossary(key, 7, "en")).thenReturn(new NovelRepository.Glossary("empty-v1", Map.of(), "en"));
        when(translations.glossary(key, 7, "ko")).thenReturn(new NovelRepository.Glossary("empty-v1", Map.of(), "ko"));
        when(query.cacheKey(eq(key), eq(source), eq(7L), eq("empty-v1"), any(), eq("en"))).thenReturn("english-cache");
        when(query.cacheKey(eq(key), eq(source), eq(7L), eq("empty-v1"), any(), eq("ko"))).thenReturn("korean-cache");
        when(translations.byCache("english-cache"))
                .thenReturn(
                        Optional.of(new NovelRepository.Job("english-cache", "english", key.value(), source.revision(),
                                7, "SUCCEEDED", Map.of(segment, "A cat."), Map.of(), null, 0, 0, 0, 0, 0, 0, "en")));
        when(translations.byCache("korean-cache"))
                .thenReturn(
                        Optional.of(new NovelRepository.Job("korean-cache", "korean", key.value(), source.revision(), 7,
                                "SUCCEEDED", Map.of(segment, "고양이."), Map.of(), null, 0, 0, 0, 0, 0, 0, "ko")));

        // 두 언어를 먼저 합성한 뒤 새 서비스에서 영어만 반복해 언어별 저장 경로의 재사용을 확인한다.
        var english = service().synthesize(key, 7, source.revision(), segment, "en", 0, "en");
        var korean = service().synthesize(key, 7, source.revision(), segment, "ko", 0);
        var repeated = service().synthesize(key, 7, source.revision(), segment, "en", 0, "en");

        // 검증: 같은 revision/segment라도 목표 언어별 텍스트와 음성 자산을 구분하고 재시작 후 재사용한다.
        assertThat(english.language()).isEqualTo("en");
        assertThat(korean.language()).isEqualTo("ko");
        assertThat(repeated.cacheDisposition()).isEqualTo("HIT");
        verify(ai).synthesize(anyString(), anyString(), eq("A cat."), eq("en"), anyLong());
        verify(ai).synthesize(anyString(), anyString(), eq("고양이."), eq("ko"), anyLong());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM novel_audio_asset", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                           "SELECT COUNT(DISTINCT translation_cache_key) FROM novel_audio_segment_link", Integer.class))
                .isEqualTo(2);
    }

    // 서비스가 재시작하거나 회차 개정이 달라져도 텍스트가 같은 문장은 기존 객체를 재사용하고 수정된 문장만 새로 합성하는지 검증한다.
    @Test
    void processRestartAndUnchangedSentenceReuseDurableObjectWithoutAnotherSynthesis() {
        var first = service();
        String cat = source.segments().getFirst().id();
        String dog = source.segments().get(1).id();

        // 실행: 첫 생성 후 service를 새로 만들고 같은 객체 저장소와 DB로 재생한다.
        assertThat(first.synthesize(key, 7, source.revision(), cat, "ja", 0).cacheDisposition()).isEqualTo("MISS");
        assertThat(service().synthesize(key, 7, source.revision(), cat, "ja", 0).cacheDisposition()).isEqualTo("HIT");
        first.synthesize(key, 7, source.revision(), dog, "ja", 0);

        // 두 기존 문장을 저장한 다음 첫 문장만 바꿔 새 개정의 적중과 미적중을 비교한다.
        SourceEpisode edited = new SentenceSegmenter().segment(key, "題", List.of("虎。犬。"), null, null);
        when(query.requireCurrentRevision(key, edited.revision())).thenReturn(edited);
        assertThat(service()
                           .synthesize(key, 7, edited.revision(), edited.segments().get(1).id(), "ja", 0)
                           .cacheDisposition())
                .isEqualTo("HIT");
        assertThat(service()
                           .synthesize(key, 7, edited.revision(), edited.segments().getFirst().id(), "ja", 0)
                           .cacheDisposition())
                .isEqualTo("MISS");

        // 검증: 바뀐 첫 문장에만 새 합성이 있었고 다른 문장의 링크는 새 revision에서도 READY다.
        verify(ai, times(3)).synthesize(anyString(), anyString(), anyString(), eq("ja"), anyLong());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM novel_audio_asset WHERE state='READY'", Integer.class))
                .isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM novel_audio_segment_link", Integer.class)).isEqualTo(4);
    }

    // PUT에서 받은 검증 가능한 ETag로 첫 응답을 완성할 때 GET이 실패해도 성공하며, 이후 다시 읽을 때 재합성하지 않는지 검증한다.
    @Test
    void verifiedSinglePutReturnsTheSavedAudioWithoutAReadback() {
        // 준비: 저장소가 저장한 WAV의 ETag는 반환하지만 첫 응답에서 GET을 할 수 없는 상태다.
        objects.returnPutEtag = true;
        objects.failReads.set(true);
        String segment = source.segments().getFirst().id();

        // 실행: 첫 재생은 DB에서 READY가 확정된 동일 바이트를 받는다.
        var first = service().synthesize(key, 7, source.revision(), segment, "ja", 0);
        assertThat(first.cacheDisposition()).isEqualTo("MISS");
        assertThat(jdbc.queryForObject("SELECT state FROM novel_audio_asset", String.class)).isEqualTo("READY");

        // 검증: 새 서비스에서 캐시를 읽을 때는 영속 객체를 검사하고 다시 합성하지 않는다.
        objects.failReads.set(false);
        var replay = service().synthesize(key, 7, source.revision(), segment, "ja", 0);
        assertThat(replay.cacheDisposition()).isEqualTo("HIT");
        assertThat(replay.audioBase64()).isEqualTo(first.audioBase64());
        verify(ai, times(1)).synthesize(anyString(), anyString(), anyString(), eq("ja"), anyLong());
    }

    // 첫 업로드가 실패하면 같은 바이트를 복구에 사용하고, READY 객체 조회에 실패해도 새 유료 합성을 시작하지 않는지 검증한다.
    @Test
    void failedUploadRetriesIdenticalBytesAndStorageFailureNeverBecomesCacheMiss() {
        objects.failNextPut.set(true);
        String segment = source.segments().getFirst().id();

        // 실행: TTS는 성공했지만 첫 저장이 실패한다. 다음 명시 재생에서 보관한 같은 바이트를 업로드한다.
        assertThatThrownBy(() -> service().synthesize(key, 7, source.revision(), segment, "ja", 0))
                .hasMessage("AUDIO_STORAGE_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT state FROM novel_audio_asset", String.class)).isEqualTo("UPLOAD_FAILED");
        assertThat(service().synthesize(key, 7, source.revision(), segment, "ja", 0).cacheDisposition())
                .isEqualTo("RECOVERED");

        // 복구가 성공한 뒤 읽기만 차단해 업로드 재시도와 READY 조회 장애를 분리한다.
        objects.failReads.set(true);
        assertThatThrownBy(() -> service().synthesize(key, 7, source.revision(), segment, "ja", 0))
                .hasMessage("AUDIO_STORAGE_UNAVAILABLE");

        // 검증: 저장·조회 장애를 유료 cache miss로 바꾸지 않는다.
        verify(ai, times(1)).synthesize(anyString(), anyString(), anyString(), eq("ja"), anyLong());
    }

    private NovelAudioService service() {
        return new NovelAudioService(translations, query, ai, scheduler, assets, objects, temp.toString());
    }

    private static final class MemoryObjects implements NovelAudioObjectStore {
        private final Map<String, byte[]> content = new ConcurrentHashMap<>();
        private final Map<String, String> contentTypes = new ConcurrentHashMap<>();
        private final AtomicBoolean failNextPut = new AtomicBoolean();
        private final AtomicBoolean failReads = new AtomicBoolean();
        private boolean returnPutEtag;

        @Override
        public void put(String key, Path file, String type, long bytes, String sha) {
            if (failNextPut.compareAndSet(true, false))
                throw unavailable();
            try {
                content.put(key, Files.readAllBytes(file));
                contentTypes.put(key, type);
            } catch (Exception failure) {
                throw unavailable();
            }
        }

        /** 오디오 파일을 저장하고 모의 저장소가 지원하는 경우 검증 가능한 ETag를 돌려준다. */
        @Override
        public String putAndGetEtag(String key, Path file, String type, long bytes, String sha) {
            put(key, file, type, bytes, sha);
            if (!returnPutEtag) {
                return null;
            }
            // 입력 파일이 아닌 실제 저장된 바이트를 해시해 업로드 검증 응답을 흉내 낸다.
            try {
                String digest = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(content.get(key)));
                return '"' + digest + '"';
            } catch (java.security.NoSuchAlgorithmException failure) {
                throw new IllegalStateException(failure);
            }
        }

        /** 객체의 길이·해시·미디어 타입을 읽는다. 키가 없으면 실제 저장소와 같은 Missing을 던진다. */
        @Override
        public ObjectInfo head(String key) {
            byte[] bytes = content.get(key);
            if (bytes == null)
                throw new Missing();
            return new ObjectInfo(bytes.length, sha(bytes), contentTypes.get(key));
        }

        /** 저장된 객체와 미디어 타입을 돌려주며, 장애 플래그와 키 누락을 각각 다른 오류로 전달한다. */
        @Override
        public ObjectData read(String key, int maxBytes) {
            // 조회 장애를 키 검색보다 먼저 적용해 실패가 빈 결과로 처리되지 않게 한다.
            if (failReads.get())
                throw unavailable();
            byte[] bytes = content.get(key);
            if (bytes == null)
                throw new Missing();
            return new ObjectData(bytes, contentTypes.get(key));
        }

        private static NovelProblem unavailable() {
            return new NovelProblem("AUDIO_STORAGE_UNAVAILABLE", 503, true, 1000);
        }

        private static String sha(byte[] bytes) {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }
    }
}
