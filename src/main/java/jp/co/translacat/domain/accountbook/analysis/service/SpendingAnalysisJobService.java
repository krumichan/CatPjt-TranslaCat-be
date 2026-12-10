package jp.co.translacat.domain.accountbook.analysis.service;

import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos.Request;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos.Response;
import jp.co.translacat.domain.accountbook.analysis.repository.SpendingAnalysisJobStore;
import jp.co.translacat.domain.accountbook.analysis.repository.SpendingAnalysisJobStore.Job;
import jp.co.translacat.domain.accountbook.analysis.repository.SpendingAnalysisJobStore.Status;
import jp.co.translacat.domain.accountbook.member.enums.AccountBookMemberRole;
import jp.co.translacat.domain.accountbook.member.repository.AccountBookMemberRepository;
import jp.co.translacat.domain.support.service.SupportNotificationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.concurrent.CancellationException;

@Service
@Slf4j
public class SpendingAnalysisJobService {
    private static final Duration LEASE = Duration.ofMinutes(10);
    // AiServerClient의 250초 HTTP 제한에 결과 전송 여유를 더한다.
    private static final Duration PROVIDER_BUDGET = Duration.ofSeconds(270);
    private static final String FAILED = "SPENDING_ANALYSIS_FAILED";

    private final SpendingAnalysisJobStore store;
    private final AccountBookAccessService access;
    private final AccountBookMemberRepository members;
    private final SpendingAnalysisService analysis;
    private final SpendingAnalysisHistoryService history;
    private final SupportNotificationService notifications;
    private final TransactionTemplate tx;

    public SpendingAnalysisJobService(SpendingAnalysisJobStore store, AccountBookAccessService access,
            AccountBookMemberRepository members, SpendingAnalysisService analysis,
            SpendingAnalysisHistoryService history, SupportNotificationService notifications,
            PlatformTransactionManager transactions) {
        this.store = store;
        this.access = access;
        this.members = members;
        this.analysis = analysis;
        this.history = history;
        this.notifications = notifications;
        this.tx = new TransactionTemplate(transactions);
    }

    public record View(long id, LocalDate periodStart, LocalDate periodEndExclusive, Status status, boolean canCancel,
            boolean requestedByMe, String analysisId, String errorCode) {}

    /** 접근 가능한 가계부에 분석을 예약한다. 분석 중인 작업이 있는 장부에서는 충돌로 응답한다. */
    public View enqueue(long bookId, long userId, Request request) {
        return view(submit(bookId, userId, request, null), userId);
    }

    /** 동기 응답이 필요한 클라이언트에 완료 결과를 반환한다. 처리 중 취소되면 충돌 오류를 낸다. */
    public Response runLegacy(long bookId, long userId, Request request) {
        // 기존 모바일 POST 응답 형식과 지문 검사를 보존하며 같은 DB 슬롯을 사용한다.
        var job = submit(bookId, userId, request, Instant.now().plus(LEASE));
        return execute(job, true);
    }

    // 요청 기간을 먼저 계산한다. 실행권 기한이 없으면 처리 대기로, 있으면 동기 작업으로 장부에 등록한다.
    private Job submit(long bookId, long userId, Request request, Instant leaseUntil) {
        var range = SpendingAnalysisPeriods.resolve(request);
        try {
            // 장부에 접근할 수 있는지 트랜잭션 안에서 검사하고 같은 경계에서 장부별 실행 슬롯을 만든다.
            return Objects.requireNonNull(tx.execute(transaction -> {
                access.getAccessibleAccountBook(bookId, userId);
                return store.insert(bookId, userId, request, range, leaseUntil);
            }));
        } catch (DuplicateKeyException error) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ANALYSIS_IN_PROGRESS");
        }
    }

    /** 장부의 활성 작업을 우선 반환한다. 없으면 원래 요청자의 최근 작업을 반환하며 둘 다 없으면 null이다. */
    public View current(long bookId, long userId) {
        access.getAccessibleAccountBook(bookId, userId);
        return store.active(bookId)
                .or(() -> store.latestRequested(bookId, userId))
                .map(job -> view(job, userId))
                .orElse(null);
    }

    /** 조회 가능한 장부의 지정 작업을 반환하며, 장부 범위에 해당 번호가 없으면 미발견 오류를 낸다. */
    public View get(long bookId, long userId, long jobId) {
        access.getAccessibleAccountBook(bookId, userId);
        return view(find(bookId, jobId), userId);
    }

    /** 현재 장부 소유자의 취소를 반영하고 작업 상태를 반환한다. 소유자가 아니면 접근이 가능한 구성원도 취소할 수 없다. */
    public View cancel(long bookId, long userId, long jobId) {
        return tx.execute(transaction -> {
            // 요청자 본인이라도 현재 가계부 소유자가 아니면 취소할 수 없다.
            access.getAccessibleAccountBook(bookId, userId);
            if (!isOwner(bookId, userId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ANALYSIS_CANCEL_FORBIDDEN");
            }

            // 작업 행 잠금으로 완료와 취소를 순서대로 반영한 뒤, 같은 트랜잭션에서 실제 상태를 다시 읽는다.
            var job = lock(bookId, jobId);
            store.cancel(job.id());
            return view(lock(bookId, jobId), userId);
        });
    }

    private Job find(long bookId, long jobId) {
        return store.find(bookId, jobId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ANALYSIS_JOB_NOT_FOUND"));
    }

    private Job lock(long bookId, long jobId) {
        return store.lock(bookId, jobId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ANALYSIS_JOB_NOT_FOUND"));
    }

    private boolean isOwner(long bookId, long userId) {
        return members.existsByAccountBook_IdAndUser_IdAndRoleAndDeletedFalse(
                bookId, userId, AccountBookMemberRole.OWNER);
    }

    // 현재 상태와 소유자가 취소할 수 있는지 확인한다. 실패 세부 코드는 작업을 시작한 사용자에게만 반환한다.
    private View view(Job job, long userId) {
        boolean canCancel =
                (job.status() == Status.QUEUED || job.status() == Status.RUNNING)
                        && isOwner(job.bookId(), userId);
        return new View(job.id(), job.start(), job.endExclusive(), job.status(), canCancel, job.requestedBy() == userId,
                job.analysisId(), job.requestedBy() == userId ? job.errorCode() : null);
    }

    void expire() {
        store.expire(Instant.now());
    }

    // 다음 대기 작업을 읽고 저장소의 실행권을 얻은 작업만 처리한다. 다른 워커가 먼저 받았으면 실행하지 않는다.
    void runNext() {
        var job = store.nextQueued().orElse(null);
        if (job != null && store.claim(job.id(), Instant.now().plus(LEASE))) {
            execute(job, false);
        }
    }

    // 현재 작업으로 외부 분석을 실행한다. 실행권이 유효한 완료만 이력과 알림에 기록하고, 구형 요청의 응답 계약은 계속 적용한다.
    private Response execute(Job job, boolean legacy) {
        try {
            var request = store.request(job.id());
            if (request == null)
                throw new CancellationException();

            // 공급자 호출은 트랜잭션 밖에서 진행하고, 취소·만료를 확인한 뒤에만 시작한다.
            var result = analysis.generate(job.bookId(), job.requestedBy(), request, legacy,
                    () -> store.canCallProvider(job.id(), Instant.now().plus(PROVIDER_BUDGET)));

            // 외부 호출 뒤 접근과 완료 조건을 다시 확인한다. 분석 중 취소된 결과가 새 이력이나 알림이 되지 않게 한다.
            boolean committed = Boolean.TRUE.equals(tx.execute(transaction -> {
                access.getAccessibleAccountBook(job.bookId(), job.requestedBy());
                if (!store.complete(job.id(), result.analysisId(), Instant.now()))
                    return false;

                // 이력, 완료 상태, 수신자 한 명의 알림을 한 번에 커밋한다.
                history.save(job.bookId(), job.requestedBy(), result);
                notifications.notifySpendingAnalysisCompleted(
                        job.requestedBy(), job.bookId(), job.id(), job.start(), job.endExclusive());
                return true;
            }));
            if (!committed)
                throw new CancellationException();
            return result;
        } catch (RuntimeException error) {
            String code = errorCode(error);
            store.finishWithoutResult(job.id(), code);
            if (!(error instanceof CancellationException)) {
                // 오류 진단에 요청 본문, 거래 데이터, 사용자나 가계부 번호를 남기지 않는다.
                log.warn("Spending analysis job failed: code={}, exceptionType={}", code,
                        error.getClass().getSimpleName());
            }
            if (legacy) {
                if (error instanceof CancellationException) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "ANALYSIS_CANCELED");
                }
                throw error;
            }
            return null;
        }
    }

    // UI가 구분할 수 있는 공개 오류만 남기고 나머지는 공통 분석 실패 코드로 바꾼다.
    private static String errorCode(RuntimeException error) {
        if (error instanceof ResponseStatusException status && status.getReason() != null) {
            return switch (status.getReason()) {
                case "SPENDING_ANALYSIS_UNAVAILABLE", "STALE_SNAPSHOT", "SPENDING_ANALYSIS_TOO_LARGE" ->
                    status.getReason();
                default -> FAILED;
            };
        }
        return FAILED;
    }
}
