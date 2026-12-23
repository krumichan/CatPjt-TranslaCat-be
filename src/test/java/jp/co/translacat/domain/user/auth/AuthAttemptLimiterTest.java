package jp.co.translacat.domain.user.auth;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuthAttemptLimiterTest {
    private static final Instant START = Instant.parse("2026-10-11T10:00:00Z");
    private MutableClock clock;
    private AuthAttemptLimiter limiter;

    // 테스트마다 고정 시각의 시계와 빈 시도 저장소를 새로 만든다.
    @BeforeEach
    void prepare() {
        clock = new MutableClock();
        limiter = new AuthAttemptLimiter(clock, 10_000);
    }

    // 열 번의 비밀번호 검사 예약 이후 같은 키의 열한 번째 검사에 429와 재시도 시간을 주는지 검증한다.
    @Test
    void reservesTenChecksIncludingSuccessfulCallsAndRejectsTheEleventh() {
        // 준비 및 실행: 검사 결과를 되돌리는 API 없이 모든 예약을 유지한다.
        for (int attempt = 0; attempt < 10; attempt++) {
            limiter.acquire("login", "person@example.com");
        }

        // 검증
        assertThatThrownBy(() -> limiter.acquire("login", "person@example.com"))
                .isInstanceOfSatisfying(AuthException.class, error -> {
                    assertThat(error.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(error.getErrorCode()).isEqualTo("AUTH_PASSWORD_ATTEMPTS_EXCEEDED");
                    assertThat(error.getRetryAfterSeconds()).isEqualTo(900);
                });
    }

    // 이메일 대소문자와 공백은 같은 시도 한도를 쓰고 별도 목적의 검사는 독립적으로 계산하는지 검증한다.
    @Test
    void emailCaseAndWhitespaceCannotCreateAnotherBucketButPurposesAreIndependent() {
        // 준비
        for (int attempt = 0; attempt < 10; attempt++) {
            limiter.acquire("login", "person@example.com");
        }

        // 실행 및 검증
        assertThatThrownBy(() -> limiter.acquire("LOGIN", "  PERSON@example.com  ")).isInstanceOf(AuthException.class);
        limiter.acquire("google-link", "person@example.com");
        limiter.acquire("google-link", "42");
    }

    // 서로 다른 시각에 예약한 검사 중 정확히 15분이 지난 건만 만료되는지 고정 시계로 검증한다.
    @Test
    void slidingWindowReleasesOnlyTheChecksThatActuallyExpired() {
        // 준비: 1분 간격으로 열 번 검사해 마지막 요청은 9분에 기록된다.
        for (int attempt = 0; attempt < 10; attempt++) {
            clock.now.set(START.plusSeconds(attempt * 60L));
            limiter.acquire("login", "person@example.com");
        }

        // 실행: 15분 경계에서는 맨 처음 예약 한 건만 만료된다.
        clock.now.set(START.plusSeconds(900));
        limiter.acquire("login", "person@example.com");

        // 검증: 고정 구간 초기화로 열 건을 더 허용하지 않는다.
        assertThatThrownBy(() -> limiter.acquire("login", "person@example.com"))
                .isInstanceOfSatisfying(
                        AuthException.class, error -> assertThat(error.getRetryAfterSeconds()).isEqualTo(60));
        clock.now.set(START.plusSeconds(960));
        limiter.acquire("login", "person@example.com");
    }

    // 동시 시작시킨 80건 중 10건만 예약에 성공하고 나머지는 한도 오류로 분류되는지 검증한다.
    @Test
    void concurrentRequestsCannotReserveMoreThanTenChecks() throws Exception {
        // 모든 워커가 같은 시작 신호를 기다리게 해 예약 경쟁 조건을 만든다.
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(16);
        var futures = new ArrayList<Future<Boolean>>();
        try {
            for (int request = 0; request < 80; request++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    try {
                        limiter.acquire("login", "person@example.com");
                        return true;
                    } catch (AuthException limit) {
                        assertThat(limit.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                        return false;
                    }
                }));
            }

            // 워커를 등록한 뒤 시작 신호를 한 번 보내고 모든 결과를 수집한다.
            start.countDown();
            int accepted = 0;
            for (Future<Boolean> result : futures) {
                if (result.get(10, TimeUnit.SECONDS)) {
                    accepted++;
                }
            }

            // 검증
            assertThat(accepted).isEqualTo(10);
        } finally {
            executor.shutdownNow();
        }
    }

    // 추적 용량이 찬 상태에서 활성 키를 보존하고 예약 만료 뒤에 새 키를 받을 수 있는지 검증한다.
    @Test
    void fullCapacityFailsClosedWithoutEvictingActiveKeysAndRecoversAfterExpiry() {
        // 준비: 작은 용량으로 포화 상태를 재현한다.
        limiter = new AuthAttemptLimiter(clock, 2);
        for (int attempt = 0; attempt < 10; attempt++) {
            limiter.acquire("login", "first@example.com");
        }
        limiter.acquire("login", "second@example.com");

        // 실행 및 검증: 새 이메일이 기존의 실패 기록을 밀어내지 못한다.
        assertThatThrownBy(() -> limiter.acquire("login", "third@example.com"))
                .isInstanceOfSatisfying(AuthException.class,
                        error -> assertThat(error.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        assertThatThrownBy(() -> limiter.acquire("login", "first@example.com")).isInstanceOf(AuthException.class);

        // 실행 및 검증: 보관 기간이 지난 키를 청소하면 다시 예약할 수 있다.
        clock.now.set(START.plusSeconds(900));
        limiter.acquire("login", "third@example.com");
        limiter.acquire("login", "fourth@example.com");
    }

    // 입력 검사에서 거부된 식별자가 유일한 추적 슬롯을 점유하지 않는지 검증한다.
    @Test
    void malformedOrOversizedIdentitiesCannotOccupyLimiterCapacity() {
        // 준비
        limiter = new AuthAttemptLimiter(clock, 1);

        // 실행 및 검증
        assertThatThrownBy(() -> limiter.acquire("login", "x".repeat(10_000))).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> limiter.acquire("login", null)).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> limiter.acquire(" ", "person@example.com")).isInstanceOf(AuthException.class);
        limiter.acquire("login", "person@example.com");
    }

    // 재시도까지 1밀리초 남았을 때 Retry-After 값으로 1초를 반환하는지 검증한다.
    @Test
    void retryAfterRoundsUpSoSubsecondExpiryNeverAdvertisesZero() {
        // 준비
        for (int attempt = 0; attempt < 10; attempt++) {
            limiter.acquire("login", "person@example.com");
        }

        // 마지막 1밀리초 동안 아직 만료 전이라는 점과 초 단위 응답의 올림을 함께 확인한다.
        clock.now.set(START.plusMillis(899_999));

        // 실행 및 검증
        assertThatThrownBy(() -> limiter.acquire("login", "person@example.com"))
                .isInstanceOfSatisfying(
                        AuthException.class, error -> assertThat(error.getRetryAfterSeconds()).isEqualTo(1));
    }

    // 시계가 뒤로 보정된 동안 예약한 검사도 이전 관측 시각을 기준으로 유지되는지 검증한다.
    @Test
    void backwardClockAdjustmentCannotExpireRecentlyReservedChecksEarly() {
        // 준비: 이전에 관찰한 시각보다 서버 시계가 뒤로 보정된다.
        limiter.acquire("login", "clock-observer@example.com");
        clock.now.set(START.minusSeconds(901));
        for (int attempt = 0; attempt < 10; attempt++) {
            limiter.acquire("login", "person@example.com");
        }

        // 실행 및 검증: 시계가 복구되어도 방금 예약한 열 건이 사라지지 않는다.
        clock.now.set(START);
        assertThatThrownBy(() -> limiter.acquire("login", "person@example.com")).isInstanceOf(AuthException.class);
    }

    private static class MutableClock extends Clock {
        final AtomicReference<Instant> now = new AtomicReference<>(START);

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
