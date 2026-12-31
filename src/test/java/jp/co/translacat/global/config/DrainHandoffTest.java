package jp.co.translacat.global.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** 소유 회수 도중 실제 작업 스레드가 남아 있는 경우와 인수·복귀 경계를 검증한다. */
class DrainHandoffTest {
    @TempDir
    Path directory;

    // 원자 교체할 입력을 완성한 후에만 후보에 공개한다.
    private void publish(Path owner, String value) throws Exception {
        Path staged = Files.writeString(directory.resolve("next"), value);
        Files.move(staged, owner, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    // 게이트가 반납돼도 작업 스레드의 자연 종료보다 먼저 소진으로 판정하지 않는다.
    @Test
    void waitsForDetachedJobBeforePromotionAndRollback() throws Exception {
        // 준비
        Path owner = directory.resolve("owner");
        var blue = new RuntimeActivity(owner, "blue_001");
        var green = new RuntimeActivity(owner, "green_01");
        var entered = new CountDownLatch(1);
        var finish = new CompletableFuture<Void>();
        var completions = new AtomicInteger();

        // 실행. 구판 콜백을 반환하고 별도 실행기만 진행 중인 상태에서 소유를 회수한다.
        publish(owner, "blue_001");
        try (var workers = Executors.newSingleThreadExecutor()) {
            blue.runScheduled(() -> RuntimeActivity.submit(workers, () -> {
                entered.countDown();
                finish.orTimeout(5, TimeUnit.SECONDS).join();
                completions.incrementAndGet();
            }));
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                Files.delete(owner);
                blue.runScheduled(completions::incrementAndGet);
                green.runScheduled(completions::incrementAndGet);

                // 검증. 미결이 남아 있지만 소유 파일이 없으므로 양쪽 모두 새 호출은 시작하지 않는다.
                assertThat(blue.counts().ownership()).isEqualTo(RuntimeActivity.Ownership.ABSENT);
                assertThat(blue.counts().scheduled()).isZero();
                assertThat(blue.counts().submitted()).isOne();
                assertThat(green.counts().accepted()).isZero();
                assertThat(completions.get()).isZero();
            } finally {
                finish.complete(null);
            }
        }

        // 자연 완료 후에만 신판 소유를 주고, 소유 회수 후 구판으로 복귀한다.
        assertThat(blue.counts().submitted()).isZero();
        assertThat(completions.get()).isOne();
        publish(owner, "green_01");
        green.runScheduled(completions::incrementAndGet);
        blue.runScheduled(completions::incrementAndGet);
        Files.delete(owner);
        assertThat(green.counts().scheduled()).isZero();
        assertThat(green.counts().submitted()).isZero();
        publish(owner, "blue_001");
        green.runScheduled(completions::incrementAndGet);
        blue.runScheduled(completions::incrementAndGet);
        assertThat(completions.get()).isEqualTo(3);
        assertThat(blue.counts().accepted()).isEqualTo(2);
        assertThat(green.counts().accepted()).isOne();
    }
}
