package jp.co.translacat.domain.accountbook.analysis.service;

import jp.co.translacat.global.config.RuntimeActivity;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(prefix = "translacat.embedded", name = "accountbook-enabled",
        havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class SpendingAnalysisJobWorker {
    private static final int WORKERS = 2;

    private final SpendingAnalysisJobService jobs;
    private final ExecutorService executor =
            new ThreadPoolExecutor(WORKERS, WORKERS, 0, TimeUnit.SECONDS, new SynchronousQueue<>());

    /**
     * 만료된 분석 작업을 먼저 종료 처리한 뒤 여유가 있는 워커에 다음 DB 작업을 배정한다.
     * 워커가 모두 사용 중이면 배정을 멈추고 나머지는 DB에서 대기한다.
     */
    @Scheduled(fixedDelayString = "${account-book.spending-analysis.poll-delay-ms:2000}")
    public void poll() {
        // 긴 호출은 별도 워커가 실행하며 메모리 큐 대신 DB에만 대기 작업을 둔다.
        jobs.expire();

        // 이번 배정 전에 만료가 처리되어야 기한을 지난 요청이 워커를 차지하지 않는다. 메모리 대기열은 사용하지 않는다.
        for (int index = 0; index < WORKERS; index++) {
            try {
                RuntimeActivity.submit(executor, jobs::runNext);
            } catch (RejectedExecutionException busy) {
                break;
            }
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
