package jp.co.translacat.domain.imagetranslation;

import jp.co.translacat.global.config.RuntimeActivity;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import static jp.co.translacat.domain.imagetranslation.ImageTranslationJobs.JOB_RESULT_TTL_MS;
import static jp.co.translacat.domain.imagetranslation.ImageTranslationJobs.now;
import static jp.co.translacat.domain.imagetranslation.ImageTranslationTypes.*;

@Component
@ConditionalOnProperty(prefix = "translacat.image-translation", name = "enabled", havingValue = "true")
class ImageTranslationWorker {
    private static final Logger LOGGER = LoggerFactory.getLogger(ImageTranslationWorker.class);
    private static final int ATTEMPT_LIMIT = 3;
    private static final long LEASE_MS = Duration.ofMinutes(2).toMillis();
    private static final long CLEANUP_GRACE_MS = Duration.ofMinutes(3).toMillis();
    private static final long CLEANUP_RETRY_MS = Duration.ofMinutes(1).toMillis();

    private final ImageTranslationStore store;
    private final ImageTranslationInput input;
    private final ImageTranslationEngine engine;
    private final ImageTranslationAssets assets;
    private final ExecutorService workers;
    private final Semaphore capacity;
    private final AtomicBoolean cleanupRunning = new AtomicBoolean();

    // 웹툰의 병렬 작업 상한을 다른 기능 작업자와 분리한다.
    ImageTranslationWorker(ImageTranslationStore store, ImageTranslationInput input, ImageTranslationEngine engine,
            ImageTranslationAssets assets, @Value("${translacat.image-translation.workers:4}") int concurrency) {
        if (concurrency < 1 || concurrency > 8) {
            throw new IllegalArgumentException("Image translation worker count must be between 1 and 8");
        }
        this.store = store;
        this.input = input;
        this.engine = engine;
        this.assets = assets;
        capacity = new Semaphore(concurrency);
        var threadFactory = Thread.ofPlatform().name("image-translation-", 0).factory();
        workers = Executors.newFixedThreadPool(concurrency, threadFactory);
    }

    // 여유 슬롯만큼 오래 대기한 회차를 순회해 회차별 첫 순서부터 접수한다.
    @Scheduled(fixedDelayString = "${translacat.image-translation.poll-ms:250}")
    void dispatch() {
        int slots = capacity.availablePermits();
        if (slots == 0) {
            return;
        }
        List<UUID> candidates = store.workIds(now());

        // 회차를 한 번씩 순회한 뒤 남은 실행 슬롯에 추가 페이지를 배정한다.
        for (int round = 0; round < slots && capacity.availablePermits() > 0; round++) {
            boolean scheduled = false;
            for (UUID id : candidates) {
                if (!capacity.tryAcquire()) {
                    return;
                }
                Runnable task;
                try {
                    task = store.transaction(() -> claim(id));
                } catch (RuntimeException error) {
                    capacity.release();
                    throw error;
                }
                if (task == null) {
                    capacity.release();
                    continue;
                }
                queueReserved(task);
                scheduled = true;
            }
            if (!scheduled) {
                return;
            }
        }
    }

    // 정리 작업이 이미 실행 중이거나 빈 슬롯이 없으면 다음 폴링까지 기다린다.
    // 실제 저장소 I/O는 전용 실행기의 한 슬롯을 사용한다.
    @Scheduled(fixedDelayString = "${translacat.image-translation.cleanup-poll-ms:30000}")
    void dispatchCleanup() {
        if (capacity.availablePermits() == 0 || !cleanupRunning.compareAndSet(false, true)) {
            return;
        }

        // 중복 정리를 막는 표시를 먼저 잡는다. 그사이 슬롯이 소진되면 표시를 풀어 다음 폴링에서 다시 시도한다.
        if (!queue(() -> {
            try {
                cleanup();
            } finally {
                cleanupRunning.set(false);
            }
        })) {
            cleanupRunning.set(false);
        }
    }

    // 종료 시 이 모듈의 스레드만 정리한다. 완료되지 않은 임대는 재기동 후 만료 기준으로 복구한다.
    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }

    // 다른 스케줄을 기다리지 않고 작업 한 개의 슬롯을 예약한다. 예약하지 못하면 false를 반환하고, 실행기 제출 오류는 전파한다.
    private boolean queue(Runnable task) {
        if (!capacity.tryAcquire()) {
            return false;
        }
        queueReserved(task);
        return true;
    }

    // 예약한 슬롯이 닫힌 실행기에서 거절되더라도 자원 수를 보존한다.
    private void queueReserved(Runnable task) {
        try {
            RuntimeActivity.submit(workers, () -> execute(task));
        } catch (java.util.concurrent.RejectedExecutionException error) {
            capacity.release();
            throw error;
        }
    }

    // 실행 실패가 후속 작업을 막지 않도록 슬롯과 안전한 상태 로그를 관리한다.
    private void execute(Runnable task) {
        try {
            task.run();
        } catch (RuntimeException error) {
            LOGGER.warn("Image translation worker failed: {}", error.getClass().getSimpleName());
        } finally {
            capacity.release();
        }
    }

    // 짧은 DB 잠금에서 회차 또는 페이지 실행권만 부여한다.
    private Runnable claim(UUID id) {
        Job job = store.lockWritableJob(id);
        long time = now();
        if (job == null || job.expiresAt <= time) {
            return null;
        }
        if (job.status == JobStatus.PREPARING) {
            return claimPreparation(job, time);
        }
        if (job.status != JobStatus.QUEUED && job.status != JobStatus.RUNNING) {
            return null;
        }

        // 이전 작업자가 재기동 등으로 반환하지 못한 페이지도 임대가 끝나면 회수한다.
        boolean changed = false;
        for (Page page : job.pages) {
            if (!claimable(page, time)) {
                continue;
            }
            if (page.attempt >= ATTEMPT_LIMIT) {
                page.state = PageState.FAILED;
                page.lease = null;
                page.failure = new Failure("WORKER_TIMEOUT", Stage.OCR, true);
                changed = true;
                continue;
            }
            page.attempt++;
            page.lease = UUID.randomUUID();
            page.leaseUntil = time + LEASE_MS;
            page.state = PageState.RUNNING;
            job.status = JobStatus.RUNNING;
            touch(job, time);
            var claim = new PageClaim(job.id, page.id, page.lease, job.sourceLanguage, job.targetLanguage, page);
            return () -> runPage(claim);
        }
        if (changed) {
            settle(job, time);
            touch(job, time);
        }
        return null;
    }

    // 잠긴 작업의 준비 임대가 비어 있고 시도 여유가 있으면 새 권한을 저장한다.
    // 이전 임대가 살았거나 준비 시도를 소진했다면 실행할 작업을 넘기지 않는다.
    private Runnable claimPreparation(Job job, long time) {
        if (job.prepareLeaseUntil > time) {
            return null;
        }
        if (job.prepareAttempts >= ATTEMPT_LIMIT) {
            job.status = JobStatus.FAILED;
            job.failure = new Failure("PREPARATION_TIMEOUT", Stage.ACQUIRE, false);
            job.expiresAt = time + JOB_RESULT_TTL_MS;
            touch(job, time);
            return null;
        }
        // 준비 권한을 획득한 호출만 시도를 늘린다. 토큰을 DB에 반영한 뒤 그 토큰을 사용한 실행 본문을 반환한다.
        job.prepareAttempts++;
        job.prepareLease = UUID.randomUUID();
        job.prepareLeaseUntil = time + LEASE_MS;
        touch(job, time);
        var claim = new PrepareClaim(job, job.prepareLease);
        return () -> prepare(claim);
    }

    // 준비 임대로 받은 작업의 압축·이미지·링크 원본을 DB 잠금 밖에서 확인하고 결과 또는 준비 오류를 완료 단계에 전달한다.
    private void prepare(PrepareClaim claim) {
        Prepared prepared = null;
        Failure failure = null;
        try {
            prepared = input.prepare(claim.job());
            if (prepared.pages().isEmpty()) {
                failure = new Failure("INVALID_IMAGE", Stage.VALIDATE, false);
            }
        } catch (WorkFailure error) {
            failure = error.failure;
        } catch (IOException | RuntimeException error) {
            logFailure("prepare", error);
            failure = new Failure(claim.job().sourceKind == SourceKind.LINK
                    ? "LINK_PREPARATION_INVALID" : "ASSET_STORE_TEMPORARY", Stage.ACQUIRE, true);
        }

        // 저장과 재시도 판단은 현재 임대를 확인하는 완료 트랜잭션에 맡긴다.
        finishPreparation(claim, prepared, failure);
    }

    // 접수 상태와 임대 토큰·기한을 다시 확인해 아직 권한을 보유한 준비 결과만 반영한다.
    // 일시 오류에 재시도 여유가 있으면 후보를 공개하기 전에 다음 준비 시각을 기록한다.
    private void finishPreparation(PrepareClaim claim, Prepared prepared, Failure failure) {
        store.transaction(() -> {
            Job job = store.lockWritableJob(claim.job().id);
            long time = now();
            if (job == null
                    || job.status != JobStatus.PREPARING
                    || job.expiresAt <= time
                    || !claim.token().equals(job.prepareLease)
                    || job.prepareLeaseUntil <= time) {
                return null;
            }
            // 임대와 현재 작업이 일치한 경우에만 기존 임대를 반환한다. 그래야 다른 준비 작업의 소유권을 지우지 않는다.
            job.prepareLease = null;
            job.prepareLeaseUntil = 0;

            // 일시적인 준비 오류는 같은 후보 원본을 최대 세 번 확인한다.
            if (failure != null && failure.retryable() && job.prepareAttempts < ATTEMPT_LIMIT) {
                job.prepareLeaseUntil = time + retryDelay(job.prepareAttempts);
                touch(job, time);
                return null;
            }

            // 준비 시도를 마친 뒤에만 페이지와 표시 정보를 저장하며, 실패가 확정된 경우 결과 보존 기한도 함께 설정한다.
            if (prepared != null) {
                job.pages = prepared.pages();
                job.inputIssues = prepared.issues();
                job.attribution = prepared.attribution();
            }
            job.status = failure == null ? JobStatus.READY : JobStatus.FAILED;
            if (failure != null) {
                job.failure = new Failure(failure.code(), failure.stage(), false);
                job.expiresAt = time + JOB_RESULT_TTL_MS;
            }
            touch(job, time);
            return null;
        });
    }

    // 페이지 임대로 받은 작업에서 원본을 얻고 검증 지문이 일치하는 이미지 한 장을 OCR·번역에 넘긴다.
    // 지금 단계의 오류를 분류해 현재 임대를 다시 확인하는 완료 처리로 전달한다.
    private void runPage(PageClaim claim) {
        Page page = claim.page();
        EngineResult result = null;
        Failure failure = null;
        Stage stage = page.sourcePath == null ? Stage.STORE : Stage.ACQUIRE;
        try {
            if (page.image == null) {
                input.acquire(claim.jobId(), page);
            }

            // 링크 원본의 준비가 끝나면 실제 저장본을 다시 읽어 같은 원본인지 확인한 뒤에만 엔진에 전달한다.
            stage = Stage.STORE;
            byte[] bytes = input.imageBytes(claim.jobId(), page.objectId);
            if (!ImageTranslationAssets.hash(bytes).equals(page.sha256)) {
                throw new WorkFailure("ORIGINAL_MISMATCH", Stage.STORE, false);
            }
            stage = Stage.OCR;
            result = engine.process(bytes, page.image, claim.sourceLanguage(), claim.targetLanguage());
            if (result.state() == PageState.FAILED) {
                Stage reason = "TRANSLATION_TEMPORARY".equals(result.errorCode()) ? Stage.TRANSLATE : Stage.OCR;
                failure = new Failure(result.errorCode(), reason, result.retryable());
            }
        } catch (WorkFailure error) {
            failure = error.failure;
        } catch (IOException | RuntimeException error) {
            logFailure("page", error);
            String code = switch (stage) {
                case ACQUIRE -> "LINK_ASSET_UNAVAILABLE";
                case OCR -> "OCR_TEMPORARY";
                default -> "ASSET_STORE_TEMPORARY";
            };
            failure = new Failure(code, stage, true);
        }

        // 오류가 있어도 완료 경계로 넘겨 만료된 임대인지, 재시도 또는 최종 결과인지 판단한다.
        finishPage(claim, result, failure);
    }

    // 현재 작업과 페이지 임대가 모두 유효한 결과만 저장한다.
    // 원본 픽셀 한도를 확인한 뒤 결과·재시도 여부와 전체 작업 집계를 같은 트랜잭션에서 갱신한다.
    private void finishPage(PageClaim claim, EngineResult result, Failure failure) {
        store.transaction(() -> {
            Job job = store.lockWritableJob(claim.jobId());
            long time = now();
            if (job == null || job.status != JobStatus.RUNNING || job.expiresAt <= time) {
                return null;
            }
            Page page = job.pages.stream().filter(candidate -> candidate.id.equals(claim.pageId())).findFirst()
                    .orElse(null);
            if (page == null
                    || page.state != PageState.RUNNING
                    || !claim.token().equals(page.lease)
                    || page.leaseUntil <= time) {
                return null;
            }

            // 링크에서 뒤늦게 알게 된 픽셀도 전체 작업 상한을 적용한 뒤 공개한다.
            Failure finalFailure = failure;
            if (page.image == null && claim.page().image != null) {
                long pixels = job.pages.stream().filter(candidate -> candidate.image != null)
                        .mapToLong(candidate -> candidate.image.pixels()).sum();
                if (pixels + claim.page().image.pixels() > MAX_EPISODE_PIXELS) {
                    finalFailure = new Failure("INPUT_LIMIT_EXCEEDED", Stage.VALIDATE, false);
                } else if (claim.page().sha256 != null) {
                    page.image = claim.page().image;
                    page.sha256 = claim.page().sha256;
                }
            }

            // 확정된 일부 결과도 보존하되 완료 건수에는 포함하지 않는다.
            page.lease = null;
            page.leaseUntil = 0;
            if (result != null && page.image != null) {
                page.result = result;
            }
            page.failure = finalFailure;
            if (finalFailure == null) {
                page.state = result.state();
            } else if (finalFailure.retryable() && page.attempt < ATTEMPT_LIMIT) {
                page.state = PageState.PENDING;
                page.nextRun = time + retryDelay(page.attempt);
            } else {
                page.state = PageState.FAILED;
            }

            // 페이지의 다음 상태가 결정된 뒤 전체를 집계해 재시도 예정 페이지를 최종 집계에 넣지 않는다.
            settle(job, time);
            touch(job, time);
            return null;
        });
    }

    // 실행 또는 재시도 예정 페이지가 하나라도 있으면 전체 작업을 계속 진행 상태로 둔다.
    // 모든 페이지가 끝났으면 읽을 수 있는 개수로 최종 상태와 보관 시각을 정한다.
    private static void settle(Job job, long time) {
        if (job.pages.stream().anyMatch(page -> page.state == PageState.PENDING || page.state == PageState.RUNNING)) {
            return;
        }
        long readable = job.pages.stream()
                .filter(page -> page.state == PageState.READY || page.state == PageState.NO_TEXT)
                .count();
        if (readable == job.pages.size()) {
            job.status = JobStatus.SUCCEEDED;
        } else {
            job.status = readable == 0 ? JobStatus.FAILED : JobStatus.PARTIAL_FAILED;
        }
        job.expiresAt = time + JOB_RESULT_TTL_MS;
    }

    // 만료를 먼저 고정한 뒤 객체 정리를 시도하고 성공 뒤 짧은 오류 응답 이력만 남긴다.
    private void cleanup() {
        long time = now();
        for (UUID id : store.expiredIds(time)) {
            store.transaction(() -> {
                Job job = store.lockWritableJob(id);
                if (job != null && job.status != JobStatus.EXPIRED && job.expiresAt <= time) {
                    job.status = JobStatus.EXPIRED;
                    job.pages = List.of();
                    job.inputs = List.of();
                    job.inputIssues = List.of();
                    job.sourceLink = null;
                    job.attribution = null;
                    job.cleanupDue = time + CLEANUP_GRACE_MS;
                    job.tombstoneUntil = time + JOB_RESULT_TTL_MS;
                    touch(job, time);
                }
                return null;
            });
        }

        // 정리 호출 중 실패해도 DB 이력을 지우지 않고 다음 정리 시도 시각을 기록한다.
        for (UUID id : store.cleanupIds(time)) {
            removeExpiredAssets(id, time);
        }
    }

    // 정리 권한을 예약하고, 저장소 실행 이후 소유자와 작업 이력을 다시 잠근다.
    private void removeExpiredAssets(UUID id, long time) {
        long lease = time + CLEANUP_GRACE_MS;
        boolean acquired = Boolean.TRUE.equals(store.transaction(() -> {
            Job job = store.lockWritableJob(id);
            if (job == null || job.status != JobStatus.EXPIRED || job.cleanupDue > time) {
                return false;
            }
            job.cleanupDue = lease;
            store.save(job, time);
            return true;
        }));
        if (!acquired) {
            return;
        }

        // I/O 중 계정 삭제가 시작됐다면 이 실행이 저장 상태를 다시 살리지 않는다.
        boolean removed = removeAssets(id);
        store.transaction(() -> {
            Job job = store.lockWritableJob(id);
            if (job == null || job.status != JobStatus.EXPIRED || job.cleanupDue != lease) {
                return null;
            }
            if (removed && job.tombstoneUntil <= time) {
                store.delete(id);
                return null;
            }
            job.cleanupDue = removed ? job.tombstoneUntil : now() + CLEANUP_RETRY_MS;
            store.save(job, time);
            return null;
        });
    }

    // 저장소 실패는 재시도할 수 있도록 정리 결과만 반환한다.
    private boolean removeAssets(UUID id) {
        try {
            assets.removeJob(id);
            return true;
        } catch (IOException | RuntimeException error) {
            logFailure("cleanup", error);
            return false;
        }
    }

    // 공개 상태마다 revision과 워커의 정렬 시각을 동시에 갱신한다.
    private void touch(Job job, long time) {
        job.revision++;
        store.save(job, time);
    }

    private static boolean claimable(Page page, long time) {
        return (page.state == PageState.PENDING && page.nextRun <= time)
                || (page.state == PageState.RUNNING && page.leaseUntil <= time);
    }

    private static long retryDelay(int attempt) {
        return 1000L << Math.max(0, attempt - 1);
    }

    // 요청 URL, 이미지 및 번역문은 예외에 포함될 수 있으므로 고정 단계와 예외 유형만 남긴다.
    private static void logFailure(String phase, Exception error) {
        LOGGER.warn("Image translation operation failed: phase={}, type={}", phase, error.getClass().getSimpleName());
    }
}
