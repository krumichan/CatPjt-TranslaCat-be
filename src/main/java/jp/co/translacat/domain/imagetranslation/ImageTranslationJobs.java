package jp.co.translacat.domain.imagetranslation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static jp.co.translacat.domain.imagetranslation.ImageTranslationAssets.hash;
import static jp.co.translacat.domain.imagetranslation.ImageTranslationTypes.*;

@Service
@ConditionalOnProperty(prefix = "translacat.image-translation", name = "enabled", havingValue = "true")
class ImageTranslationJobs {
    static final long JOB_RESULT_TTL_MS = Duration.ofDays(7).toMillis();
    private static final long DRAFT_TTL_MS = Duration.ofHours(24).toMillis();
    private static final long ACTIVE_TTL_MS = Duration.ofHours(4).toMillis();
    private static final long UPLOAD_TTL_MS = Duration.ofMinutes(15).toMillis();
    private static final long READ_TTL_MS = Duration.ofMinutes(5).toMillis();
    private static final int OPEN_JOB_LIMIT = 5;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9._~-]{1,128}");
    private static final Set<String> LANGUAGES = Set.of("ja", "ko", "en");
    private static final Set<JobStatus> CANCELLABLE = Set.of(JobStatus.AWAITING_UPLOAD, JobStatus.PREPARING,
            JobStatus.READY, JobStatus.QUEUED, JobStatus.RUNNING);

    private final ImageTranslationStore store;
    private final ImageTranslationAssets assets;
    private final ImageTranslationLinks links;
    private final ObjectMapper mapper;

    ImageTranslationJobs(ImageTranslationStore store, ImageTranslationAssets assets, ImageTranslationLinks links,
            ObjectMapper mapper) {
        this.store = store;
        this.assets = assets;
        this.links = links;
        this.mapper = mapper;
    }

    // 같은 소유자와 접수 키의 재요청에는 기존 작업의 현재 스냅샷을 반환한다. 키와 본문이 다르면 충돌이고, 신규 작업·수락 기록은 한 트랜잭션에서 반영한다.
    JobView create(long owner, String key, CreateRequest request) {
        // 키와 본문 지문을 먼저 계산해 신규 저장과 재전송이 같은 기준을 사용하게 한다.
        String keyHash = keyHash(key);
        String fingerprint = fingerprint(null, request);
        try {
            return view(store.transaction(() -> {
                requireActiveOwner(owner);
                Job previous = replay(owner, Operation.CREATE, keyHash, fingerprint);
                if (previous != null) {
                    return previous;
                }

                // 재전송을 먼저 처리한 뒤에만 새 파일 선언과 외부 연결 가능 여부를 검증한다.
                long now = now();
                requireOpenSlot(owner, now);
                Job job = newJob(owner, request, now);
                store.insert(job, now);
                store.accept(owner, Operation.CREATE, keyHash, fingerprint, job.id);
                return job;
            }));
        } catch (DuplicateKeyException conflict) {
            return view(replayAfterDuplicate(owner, Operation.CREATE, keyHash, fingerprint, conflict));
        }
    }

    // 일관된 회차 스냅샷을 요청 계정에게만 반환한다.
    JobView get(long owner, UUID id) {
        return view(owned(store.findReadableJob(id, owner), owner));
    }

    // 소유자의 업로드를 확인한 뒤 준비를 예약한다. 아직 업로드가 끝나지 않았거나 티켓이 만료됐다면 현재 단계에 맞는 오류를 반환한다.
    JobView prepare(long owner, UUID id, String key) {
        Job job = owned(store.findReadableJob(id, owner), owner);

        // 자산 존재 여부는 작업 잠금 밖에서 확인하고, 실제 상태 전환은 잠근 작업에서 다시 검사한다.
        if (job.status == JobStatus.AWAITING_UPLOAD) {
            boolean uploaded = job.inputs.stream().allMatch(input -> assets.exists(job.id, input.objectId()));
            if (!uploaded) {
                throw conflict(now() >= job.uploadExpiresAt ? "UPLOAD_TICKET_EXPIRED" : "UPLOAD_INCOMPLETE");
            }
        }

        // 업로드 조회가 끝난 뒤 작업을 잠그고 아직 준비를 예약할 수 있는 상태인지 확인한다.
        return change(owner, id, key, Operation.PREPARE, null, locked -> {
            requireStatus(locked, JobStatus.AWAITING_UPLOAD);
            locked.status = JobStatus.PREPARING;
        });
    }

    // 검토한 리비전과 페이지 ID 순서로 처리 목록을 고정하고 대기 상태를 반환한다. 현재 리비전 또는 준비 상태가 다르면 변경하지 않는다.
    JobView start(long owner, UUID id, String key, Selection request) {
        return change(owner, id, key, Operation.START, request, job -> {
            requireStatus(job, JobStatus.READY);
            validateSelection(job, request);

            // 검증한 페이지 순서로 새 목록을 구성한다. 대기 상태를 만들기 전에 이 목록을 작업에 반영한다.
            List<Page> pages = new ArrayList<>();
            for (UUID pageId : request.pageIds()) {
                Page page = page(job, pageId);
                page.order = pages.size();
                pages.add(page);
            }
            job.pages = pages;
            job.status = JobStatus.QUEUED;
            job.expiresAt = now() + ACTIVE_TTL_MS;
        });
    }

    // 취소 가능한 작업의 임대와 대기 중인 페이지를 취소한다. 이미 완료한 페이지는 보존하고, 다른 상태의 작업은 충돌로 반환한다.
    JobView cancel(long owner, UUID id, String key) {
        return change(owner, id, key, Operation.CANCEL, null, job -> {
            if (!CANCELLABLE.contains(job.status)) {
                throw conflict("STATE_CONFLICT");
            }
            // 작업 취소와 함께 준비·처리 임대를 해제해 진행 중인 시도의 늦은 완료 결과가 공개되지 않게 한다.
            job.status = JobStatus.CANCELLED;
            job.expiresAt = now() + JOB_RESULT_TTL_MS;
            job.prepareLease = null;
            for (Page page : job.pages) {
                if (page.state == PageState.PENDING || page.state == PageState.RUNNING) {
                    page.state = PageState.CANCELLED;
                    page.lease = null;
                }
            }
        });
    }

    // 실패 또는 일부 실패 작업의 선택 페이지 중 재시도 가능한 실패만 작업 대기로 되돌린다. 완료 페이지와 기존 원본은 보존한다.
    JobView retry(long owner, UUID id, String key, Selection request) {
        return change(owner, id, key, Operation.RETRY, request, job -> {
            if (job.status != JobStatus.PARTIAL_FAILED && job.status != JobStatus.FAILED) {
                throw conflict("STATE_CONFLICT");
            }
            // 현재 리비전과 소유자별 자리를 확인한 뒤, 실제로 실패한 선택 페이지만 새 시도로 초기화한다.
            validateSelection(job, request);
            requireOpenSlot(owner, now());
            for (UUID pageId : request.pageIds()) {
                Page page = page(job, pageId);
                if (page.state != PageState.FAILED || page.failure == null || !page.failure.retryable()) {
                    throw invalid("INVALID_SELECTION");
                }
                page.state = PageState.PENDING;
                page.failure = null;
                page.attempt = 0;
                page.nextRun = 0;
            }

            // 선택한 모든 페이지를 처리한 뒤 작업을 대기로 바꾼다. 중간 실패는 트랜잭션에서 롤백한다.
            job.status = JobStatus.QUEUED;
            job.expiresAt = now() + ACTIVE_TTL_MS;
        });
    }

    // 소유자의 페이지 요약과 준비된 원본에 대한 시한부 읽기 주소를 반환한다. 읽기 티켓은 작업 만료 시각보다 늦게 발급하지 않는다.
    PageView pageView(long owner, UUID id, UUID pageId) {
        Job job = owned(store.findReadableJob(id, owner), owner);
        Page page = page(job, pageId);

        // 소유권을 확인한 뒤에만 읽기 주소를 구성한다. 유효 기간은 작업과 짧은 티켓 기한 중 먼저 끝나는 시각이다.
        long expires = Math.min(job.expiresAt, now() + READ_TTL_MS);
        ImageInfo image = page.image;
        EngineResult result = page.result;
        String original = image == null ? null : assets.ticket("GET", job.id, page.objectId, expires);
        return new PageView(page.id, page.order, page.state, page.fileName, page.failure, original,
                original == null ? null : iso(expires), image == null ? null : image.widthPx(),
                image == null ? null : image.heightPx(), result == null ? null : result.ocrContractVersion(),
                result == null ? List.of() : result.segments());
    }

    // 대상·기한·메서드가 일치하는 쓰기 티켓과 원래 선언한 파일 형식으로만 업로드를 받는다. 파일의 선언 길이와 실제 길이가 다르면 요청을 거절한다.
    void upload(UUID id, UUID objectId, long deadline, String ticket, String contentType, InputStream body)
            throws IOException {
        if (!assets.permits("PUT", id, objectId, deadline, ticket)) {
            throw missing();
        }
        // 티켓 확인 뒤에도 아직 업로드를 받고 있으며 요청한 객체가 원래 선언에 포함되는지 확인한다.
        Job job = unexpired(store.findReadableJob(id, null));
        requireStatus(job, JobStatus.AWAITING_UPLOAD);
        FileRequest input = job.inputs.stream()
                .filter(item -> item.objectId().equals(objectId))
                .map(Input::declaration)
                .findFirst()
                .orElseThrow(ImageTranslationJobs::missing);
        if (!input.contentType().equals(contentType)) {
            throw new RequestFailure(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE");
        }
        // 선언한 콘텐츠 타입을 확인한 뒤 스트림을 저장소로 넘기고 선언 길이를 적용한다.
        try {
            assets.put(id, objectId, body, input.sizeBytes());
        } catch (IllegalArgumentException error) {
            throw invalid("UPLOAD_CONTENT_MISMATCH");
        }
    }

    // 대상과 유효 기간에 맞는 읽기 티켓을 가진 호출에만 준비된 이미지 원본의 타입과 스트림을 반환한다. 호출자가 스트림을 닫는다.
    Original original(UUID id, UUID objectId, long deadline, String ticket) throws IOException {
        if (!assets.permits("GET", id, objectId, deadline, ticket)) {
            throw missing();
        }
        // 티켓이 유효해도 작업이 살아 있고 이미지 검증을 마친 페이지의 객체일 때만 연다.
        Job job = unexpired(store.findReadableJob(id, null));
        Page page = job.pages.stream()
                .filter(value -> value.objectId.equals(objectId) && value.image != null)
                .findFirst()
                .orElseThrow(ImageTranslationJobs::missing);
        return new Original(page.image.contentType(), assets.open(id, objectId));
    }

    // 소유권과 기존 접수를 확인하고 변경을 잠긴 작업에 반영한다. 변경, 리비전과 수락 기록은 같은 트랜잭션에서 확정된다.
    private JobView change(long owner, UUID id, String key, Operation operation, Object request,
            Consumer<Job> mutate) {
        String keyHash = keyHash(key);
        String fingerprint = fingerprint(id, request);
        try {
            Job updated = store.transaction(() -> {
                // 계정과 작업을 확인한 다음 현재 요청의 수락 기록을 먼저 찾는다. 동일한 재전송이면 변경 콜백을 다시 실행하지 않는다.
                requireActiveOwner(owner);
                Job job = owned(store.find(id, true), owner);
                Job previous = replay(owner, operation, keyHash, fingerprint);
                if (previous != null) {
                    return previous;
                }

                // 잠근 레코드의 변경과 수락 키를 함께 영속화한다.
                mutate.accept(job);
                job.revision++;
                store.save(job, now());
                store.accept(owner, operation, keyHash, fingerprint, job.id);
                return job;
            });
            return view(updated);
        } catch (DuplicateKeyException conflict) {
            return view(replayAfterDuplicate(owner, operation, keyHash, fingerprint, conflict));
        }
    }

    // 중복 키로 본 트랜잭션이 종료된 뒤 승자의 수락 기록을 다시 조회한다. 일치하는 기록이 없으면 원래 중복 예외를 전달한다.
    private Job replayAfterDuplicate(long owner, Operation operation, String keyHash, String fingerprint,
            DuplicateKeyException conflict) {
        Job accepted = store.transaction(() -> {
            requireActiveOwner(owner);
            return replay(owner, operation, keyHash, fingerprint);
        });

        // 다른 원인의 중복 예외를 성공으로 숨기지 않도록 일치하는 수락 기록이 확인된 경우에만 재전송을 반환한다.
        if (accepted == null) {
            throw conflict;
        }
        return accepted;
    }

    // 같은 소유자·작업 종류·접수 키·요청 지문의 조합에 기존 결과를 반환한다. 기록이 없으면 null, 같지 않은 지문이면 충돌이다.
    private Job replay(long owner, Operation operation, String keyHash, String fingerprint) {
        var recorded = store.accepted(owner, operation, keyHash);
        if (recorded == null) {
            return null;
        }

        // 수락 키가 존재해도 요청 지문이 같아야 기존 작업의 스냅샷을 읽을 수 있다.
        if (!recorded.fingerprint().equals(fingerprint)) {
            throw conflict("IDEMPOTENCY_CONFLICT");
        }
        return owned(store.find(recorded.jobId(), false), owner);
    }

    // 삭제 접수 계정은 작업 존재 여부를 드러내지 않고 변경을 거절한다.
    private void requireActiveOwner(long owner) {
        if (!store.lockActiveOwner(owner)) {
            throw missing();
        }
    }

    // 새 작업을 만들거나 닫힌 작업을 다시 열 때 모두 같은 소유자 한도를 지킨다.
    private void requireOpenSlot(long owner, long now) {
        if (store.openCount(owner, now) >= OPEN_JOB_LIMIT) {
            throw new RequestFailure(HttpStatus.TOO_MANY_REQUESTS, "QUOTA_EXCEEDED");
        }
    }

    // 요청 입력을 검증하고 사용자 파일명 대신 서버에서 생성한 객체 ID를 할당한다.
    private Job newJob(long owner, CreateRequest request, long now) {
        if (request == null || request.source() == null || request.source().kind() == null
                || request.sourceLanguage() == null || request.targetLanguage() == null
                || !LANGUAGES.contains(request.sourceLanguage()) || !LANGUAGES.contains(request.targetLanguage())
                || request.sourceLanguage().equals(request.targetLanguage())) {
            throw invalid("INVALID_REQUEST");
        }
        SourceRequest source = request.source();
        Job job = new Job();
        job.id = UUID.randomUUID();
        job.owner = owner;
        job.sourceKind = source.kind();
        job.sourceLanguage = request.sourceLanguage();
        job.targetLanguage = request.targetLanguage();
        job.expiresAt = now + DRAFT_TTL_MS;

        // 링크는 준비가 즉시 시작되며 파일 종류는 전송이 끝날 때까지 대기한다.
        if (source.kind() == SourceKind.LINK) {
            if (source.files() != null || source.archive() != null) {
                throw invalid("INVALID_REQUEST");
            }
            job.sourceLink = links.canonical(source.url());
            job.status = JobStatus.PREPARING;
        } else {
            job.inputs = declarations(source);
            job.status = JobStatus.AWAITING_UPLOAD;
            job.uploadExpiresAt = now + UPLOAD_TTL_MS;
        }
        return job;
    }

    // 이미지 목록 또는 ZIP 한 개의 선언을 검사해 서버 객체 ID를 발급한다. 파일 ID 중복·형식 혼합·전체 크기 제한 초과를 거절한다.
    private static List<Input> declarations(SourceRequest source) {
        boolean archive = source.kind() == SourceKind.ZIP;
        if (source.url() != null || (archive && (source.archive() == null || source.files() != null))
                || (!archive && (source.files() == null || source.archive() != null || source.files().isEmpty()))) {
            throw invalid("INVALID_REQUEST");
        }
        List<FileRequest> files = archive ? List.of(source.archive()) : source.files();
        if (files.size() > MAX_PAGES) {
            throw limitExceeded();
        }
        // 전체 형식과 장수 제한을 먼저 확인한 뒤 개별 선언과 파일 ID의 중복을 검사하고 합계를 계산한다.
        List<Input> inputs = new ArrayList<>();
        Set<String> fileIds = new HashSet<>();
        long total = 0;
        for (FileRequest file : files) {
            validateFile(file, archive);
            if (!fileIds.add(file.clientFileId())) {
                throw invalid("INVALID_REQUEST");
            }
            total += file.sizeBytes();
            inputs.add(new Input(UUID.randomUUID(), file));
        }

        // 개별 파일 한도와 별도로 합계가 전체 업로드 범위에 들어가는지 확인한다.
        if (total > MAX_UPLOAD_BYTES) {
            throw limitExceeded();
        }
        return inputs;
    }

    // 단일 파일 선언의 ID, 표시 이름, MIME 형식과 선언 바이트를 검증한다. 아카이브 여부에 따라 허용 형식과 용량 범위가 달라진다.
    private static void validateFile(FileRequest file, boolean archive) {
        if (file == null || file.clientFileId() == null || !IDENTIFIER.matcher(file.clientFileId()).matches()) {
            throw invalid("INVALID_REQUEST");
        }
        if (!ImageTranslationInput.safeFileName(file.fileName())) {
            throw invalid("INVALID_FILE_NAME");
        }
        // 파일명은 표시 메타데이터로 먼저 검증한다. 전송 형식과 용량은 ZIP과 이미지 각각의 계약을 적용한다.
        String media = file.contentType();
        if (media == null || (archive ? !"application/zip".equals(media)
                : !ImageTranslationInput.IMAGE_TYPES.contains(media))) {
            throw new RequestFailure(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE");
        }
        if (file.sizeBytes() < 1 || file.sizeBytes() > (archive ? MAX_UPLOAD_BYTES : MAX_IMAGE_BYTES)) {
            throw limitExceeded();
        }
    }

    // 현재 작업에서 검토한 리비전과 유효한 페이지 목록을 요구한다. 이전 리비전이나 중복·누락 페이지의 요청은 거절한다.
    private static void validateSelection(Job job, Selection request) {
        if (request == null || request.pageIds() == null || request.pageIds().isEmpty()
                || request.pageIds().size() > MAX_PAGES
                || request.pageIds().stream().anyMatch(id -> id == null)
                || new HashSet<>(request.pageIds()).size() != request.pageIds().size()) {
            throw invalid("INVALID_SELECTION");
        }

        // 목록 형식을 확인한 뒤 리비전을 먼저 비교한다. 현재와 같은 리비전일 때만 페이지 소속을 대조한다.
        if (request.revision() != job.revision) {
            throw conflict("STALE_REVISION");
        }
        Set<UUID> pages = new HashSet<>(job.pages.stream().map(page -> page.id).toList());
        if (!pages.containsAll(request.pageIds())) {
            throw invalid("INVALID_SELECTION");
        }
    }

    // 전체 페이지의 상태와 공개 가능한 필드만 API DTO로 투영한다.
    private JobView view(Job job) {
        long[] counts = new long[PageState.values().length];
        List<PageSummary> pages = new ArrayList<>();
        for (Page page : job.pages) {
            counts[page.state.ordinal()]++;
            pages.add(new PageSummary(page.id, page.order, page.state, page.fileName, page.failure));
        }
        Counts progress = new Counts(counts[PageState.PENDING.ordinal()], counts[PageState.RUNNING.ordinal()],
                counts[PageState.READY.ordinal()], counts[PageState.NO_TEXT.ordinal()],
                counts[PageState.FAILED.ordinal()], counts[PageState.CANCELLED.ordinal()]);

        // 전송 주소는 대기 중이면서 티켓 기한 내일 때만 반환한다.
        List<Upload> uploads = null;
        if (job.status == JobStatus.AWAITING_UPLOAD && now() < job.uploadExpiresAt) {
            uploads = job.inputs.stream().map(input -> new Upload(input.declaration().clientFileId(), "PUT",
                    assets.ticket("PUT", job.id, input.objectId(), job.uploadExpiresAt),
                    Map.of("Content-Type", input.declaration().contentType()), iso(job.uploadExpiresAt))).toList();
        }
        return new JobView(job.id, job.sourceKind, job.sourceLanguage, job.targetLanguage, job.status,
                job.revision, iso(job.expiresAt), pages, progress, uploads, job.inputIssues, job.failure,
                job.attribution);
    }

    // 다른 계정의 작업에는 만료 여부도 공개하지 않는다.
    private static Job owned(Job job, long owner) {
        if (job == null || job.owner != owner) {
            throw missing();
        }
        return unexpired(job);
    }

    // 작업을 찾지 못하면 404, 찾았지만 상태나 시각이 만료됐으면 410을 반환할 예외를 던진다. 유효한 작업은 그대로 돌려준다.
    private static Job unexpired(Job job) {
        if (job == null) {
            throw missing();
        }
        if (job.status == JobStatus.EXPIRED || job.expiresAt <= now()) {
            throw new RequestFailure(HttpStatus.GONE, "JOB_EXPIRED");
        }
        return job;
    }

    private static Page page(Job job, UUID id) {
        return job.pages.stream().filter(page -> page.id.equals(id)).findFirst()
                .orElseThrow(ImageTranslationJobs::missing);
    }

    private static void requireStatus(Job job, JobStatus status) {
        if (job.status != status) {
            throw conflict("STATE_CONFLICT");
        }
    }

    // 키를 검증한 뒤 DB collation에 의존하지 않는 해시를 만든다.
    private static String keyHash(String value) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw invalid("INVALID_REQUEST");
        }
        return hash(value.getBytes(StandardCharsets.UTF_8));
    }

    // 같은 본문을 다른 작업 경로에 재사용해도 충돌하도록 대상 ID를 포함한다.
    private String fingerprint(UUID job, Object request) {
        try {
            return hash(mapper.writeValueAsBytes(java.util.Arrays.asList(job, request)));
        } catch (JsonProcessingException error) {
            throw invalid("INVALID_REQUEST");
        }
    }

    private static RequestFailure limitExceeded() {
        return new RequestFailure(HttpStatus.PAYLOAD_TOO_LARGE, "INPUT_LIMIT_EXCEEDED");
    }

    private static RequestFailure conflict(String code) {
        return new RequestFailure(HttpStatus.CONFLICT, code);
    }

    private static RequestFailure invalid(String code) {
        return new RequestFailure(HttpStatus.BAD_REQUEST, code);
    }

    private static RequestFailure missing() {
        return new RequestFailure(HttpStatus.NOT_FOUND, "NOT_FOUND");
    }

    private static String iso(long epochMillis) {
        return Instant.ofEpochMilli(epochMillis).toString();
    }

    static long now() {
        return Instant.now().toEpochMilli();
    }

    record Original(String contentType, InputStream stream) {}
}
