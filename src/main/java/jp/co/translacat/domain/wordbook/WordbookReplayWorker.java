package jp.co.translacat.domain.wordbook;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 별도 단어장으로 전환하면 기존 탈퇴 요청과 독립적으로 만료 작업을 중지한다. */
@Component
@ConditionalOnProperty(prefix = "translacat.embedded", name = "wordbook-enabled",
        havingValue = "true", matchIfMissing = true)
class WordbookReplayWorker {
    private final WordbookCleanup cleanup;

    WordbookReplayWorker(WordbookCleanup cleanup) {
        this.cleanup = cleanup;
    }

    // 내장 단어장이 쓰는 멱등 기록만 주기적으로 제거한다.
    @Scheduled(initialDelay = 60_000, fixedDelay = 60_000)
    void purgeExpiredReplays() {
        cleanup.purgeExpiredReplays();
    }
}
