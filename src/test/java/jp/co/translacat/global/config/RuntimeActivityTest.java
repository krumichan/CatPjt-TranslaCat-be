package jp.co.translacat.global.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import jp.co.translacat.domain.user.auth.AuthAttemptLimiter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** 공용 작업을 회수하는 경계에서 콜백과 별도 작업의 실제 수명을 검증한다. */
class RuntimeActivityTest {
    @TempDir
    Path directory;

    // 콜백이 끝나도 실행 대기 중인 작업이 남으면 인계를 마칠 수 없다.
    @Test
    void countsWorkAcrossRevocation() throws Exception {
        // 준비
        Path owner = Files.writeString(directory.resolve("owner"), "green_01");
        var tracker = new RuntimeActivity(owner, "green_01");
        var pending = new AtomicReference<Runnable>();

        // 실행. 예약 처리 중에 소유를 회수한 상태를 만든다.
        tracker.runScheduled(() -> {
            RuntimeActivity.submit(pending::set, () -> assertThat(tracker.counts().submitted()).isOne());
            assertThat(tracker.counts().scheduled()).isOne();
            try {
                Files.delete(owner);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
            assertThat(tracker.counts().ownership()).isEqualTo(RuntimeActivity.Ownership.ABSENT);
            assertThat(tracker.counts().scheduled()).isOne();
        });

        // 검증. 다음 콜백은 차단하고 이미 수락한 실행만 한 번 완료한다.
        tracker.runScheduled(() -> { throw new AssertionError("second owner"); });
        assertThat(tracker.counts().scheduled()).isZero();
        assertThat(tracker.counts().submitted()).isOne();
        pending.get().run();
        assertThat(tracker.counts().submitted()).isZero();
        assertThat(tracker.counts().accepted()).isOne();
    }

    // 제출 거절, 실행 실패, 예약 예외가 각각 원래 호출자에게 도달하고 슬롯은 한 번만 반납한다.
    @Test
    void releasesFailedSubmissionsExactlyOnce() throws Exception {
        // 준비
        Path owner = Files.writeString(directory.resolve("owner"), "green_01");
        var tracker = new RuntimeActivity(owner, "green_01");

        // 실행
        assertThatThrownBy(() -> tracker.runScheduled(() -> RuntimeActivity.submit(task -> {
            throw new RejectedExecutionException();
        }, () -> {}))).isInstanceOf(RejectedExecutionException.class);
        assertThatThrownBy(() -> tracker.runScheduled(() -> RuntimeActivity.submit(Runnable::run, () -> {
            throw new IllegalStateException();
        }))).isInstanceOf(IllegalStateException.class);

        // 검증
        assertThat(tracker.counts().accepted()).isEqualTo(2);
        assertThat(tracker.counts().scheduled()).isZero();
        assertThat(tracker.counts().submitted()).isZero();
        Files.writeString(owner, "broken");
        assertThat(tracker.counts().ownership()).isEqualTo(RuntimeActivity.Ownership.UNKNOWN);
    }

    // 인증 식별자는 판정에만 쓰고 파일에는 상태의 유무와 이번 확인 번호만 남긴다.
    @Test
    void repliesOnlyToValidChallengesWithoutIdentities() throws Exception {
        // 준비
        var tracker = new RuntimeActivity(directory.resolve("owner"), "green_01");
        var container = new DefaultListableBeanFactory();
        var limiter = new AuthAttemptLimiter();
        container.registerSingleton("limiter", limiter);
        var reporter = new DrainReporting(tracker, container.getBeanProvider(LocalDrainState.class),
                container.getBeanProvider(HikariDataSource.class), container.getBeanProvider(ThreadPoolTaskExecutor.class));
        reporter.start();
        Path status = reporter.status();

        // 실행과 검증. 잘못된 번호에는 응답하지 않고 누계와 현재 처리 수를 분리한다.
        try {
            Files.writeString(tracker.challenge(), "invalid");
            await().during(Duration.ofMillis(600)).atMost(Duration.ofSeconds(3))
                    .until(() -> !Files.exists(status));
            Files.writeString(tracker.challenge(), "c".repeat(32));
            Files.setLastModifiedTime(tracker.challenge(), java.nio.file.attribute.FileTime.fromMillis(1));
            await().during(Duration.ofMillis(600)).atMost(Duration.ofSeconds(3))
                    .until(() -> !Files.exists(status));
            tracker.entered();
            JsonNode first = inspect(tracker, status, "a".repeat(32));
            assertThat(first.at("/counts/activeRequests").asInt(-1)).isOne();
            assertThat(first.at("/local/AUTH").asBoolean(true)).isFalse();
            assertThat(first.get("borrowed").asInt()).isEqualTo(-1);

            limiter.acquire("login", "private-test-identity");
            tracker.left();
            JsonNode next = inspect(tracker, status, "b".repeat(32));
            assertThat(next.at("/counts/requests").asInt(-1)).isOne();
            assertThat(next.at("/counts/activeRequests").asInt(-1)).isZero();
            assertThat(next.at("/local/AUTH").asBoolean()).isTrue();
            assertThat(next.toString()).doesNotContain("private-test-identity", "login");
            assertThat(next.get("instance")).isEqualTo(first.get("instance"));
        } finally {
            reporter.close();
        }
        assertThat(status.getParent()).doesNotExist();
    }

    // 오직 새 번호가 일치하는 완료 파일만 읽는다.
    private JsonNode inspect(RuntimeActivity tracker, Path status, String nonce) throws Exception {
        Files.writeString(tracker.challenge(), nonce);
        ObjectMapper reader = new ObjectMapper();
        await().atMost(Duration.ofSeconds(5)).until(() -> Files.exists(status)
                && reader.readTree(Files.readAllBytes(status)).get("nonce").asText().equals(nonce));
        return reader.readTree(Files.readAllBytes(status));
    }
}
