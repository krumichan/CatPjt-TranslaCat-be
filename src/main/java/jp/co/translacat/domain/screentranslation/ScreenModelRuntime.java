package jp.co.translacat.domain.screentranslation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** 한 Core 인스턴스에 CPU 추론 프로세스 하나만 두고 전환·추론·해제를 직렬화한다. */
@Service
@ConditionalOnProperty(prefix = "translacat.screen-server", name = "enabled", havingValue = "true")
class ScreenModelRuntime {
    private final ScreenCpuEngine engine;
    private final ScreenHostLease lease;
    private final ScheduledExecutorService reaper = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("screen-model-expiry").factory());
    private final ReentrantLock gate = new ReentrantLock();
    private final long idleNanos;
    private Ticket ticket;
    private long owner;
    private long lastUsed;
    private boolean stopped;

    // 사용자 요청으로는 모델 경로나 실행 옵션을 지정할 수 없다.
    ScreenModelRuntime(ScreenCpuEngine engine, ScreenHostLease lease,
            @Value("${translacat.screen-server.idle-seconds:300}") int idleSeconds) {
        this.engine = engine;
        this.lease = lease;
        this.idleNanos = Duration.ofSeconds(Math.clamp(idleSeconds, 1, 3600)).toNanos();
    }

    // 세대별 자식 정리는 공용 예약의 소유권이 회수된 뒤에도 실행해야 한다.
    @PostConstruct
    void watch() {
        reaper.scheduleWithFixedDelay(() -> {
            try {
                expire();
            } catch (RuntimeException unavailable) {
                // 종료를 확인하지 못하면 잠금을 유지한 채 다음 주기에 다시 회수한다.
            }
        }, 5, 5, TimeUnit.SECONDS);
    }

    record Ticket(UUID generation, String model) {
    }

    // 동시에 요청한 두 관리자 중 먼저 잠금을 얻은 쪽만 실행한다. 이전 탭에 발급한 식별자는 무효화한다.
    Ticket select(long user, String model) {
        if (!"basic".equals(model) && !"game".equals(model)) {
            throw ScreenProblem.invalid();
        }
        enter();
        try {
            if (ticket == null || !ticket.model().equals(model) || !engine.alive()) {
                unload();
                lease.acquire();
                engine.start(model);
            }
            if (!lease.eligible()) {
                throw ScreenProblem.unavailable();
            }
            owner = user;
            ticket = new Ticket(UUID.randomUUID(), model);
            lastUsed = System.nanoTime();
            return ticket;
        } catch (RuntimeException failure) {
            unload();
            throw ScreenProblem.unavailable();
        } finally {
            gate.unlock();
        }
    }

    // 기존 선택만 허용한다. 이전 세대가 늦게 도착해 새 모델을 다시 바꾸는 일을 막는다.
    String translate(long user, UUID generation, String source, String text) {
        if (text == null || text.isBlank() || text.codePointCount(0, text.length()) > 360
                || !("ko".equals(source) || "ja".equals(source))) {
            throw ScreenProblem.invalid();
        }

        enter();
        try {
            requireTicket(user, generation);
            try {
                // 유휴 상태에서 같은 선택이 유지된 경우에만 메모리로 다시 올린다.
                lease.acquire();
                if (!engine.alive()) {
                    engine.start(ticket.model());
                }
                if (!lease.eligible()) {
                    throw ScreenProblem.unavailable();
                }
                String answer = engine.translate(source, text);
                if (answer == null || answer.isBlank() || answer.length() > 10_000) {
                    throw ScreenProblem.unavailable();
                }
                lastUsed = System.nanoTime();
                return answer;
            } catch (RuntimeException failure) {
                unload();
                throw ScreenProblem.unavailable();
            }
        } finally {
            gate.unlock();
        }
    }

    // 명시적 해제는 선택 주체와 세대가 모두 일치해야 한다.
    void release(long user, UUID generation) {
        enter();
        try {
            requireTicket(user, generation);
            unload();
        } finally {
            gate.unlock();
        }
    }

    // 유휴 판정은 추론 종료 시점부터 센다. 진행 중이면 다음 주기에 확인한다.
    void expire() {
        if (!gate.tryLock()) {
            return;
        }
        try {
            if (stopped) {
                return;
            }
            if (ticket == null || !lease.eligible()) {
                unload();
            } else if (!engine.alive() || System.nanoTime() - lastUsed >= idleNanos) {
                engine.stop();
                lease.release();
            }
        } finally {
            gate.unlock();
        }
    }

    // 앱 종료 시 현재 요청이 끝난 뒤 자식 프로세스의 종료를 확인한다.
    @PreDestroy
    void shutdown() {
        reaper.shutdown();
        gate.lock();
        try {
            stopped = true;
            unload();
        } finally {
            gate.unlock();
        }
    }

    // 요청을 무한 대기열에 쌓지 않고 화면에서 다시 선택할 수 있게 한다.
    private void enter() {
        if (!gate.tryLock()) {
            throw new ScreenProblem(HttpStatus.CONFLICT, "MODEL_BUSY");
        }
        if (stopped) {
            gate.unlock();
            throw ScreenProblem.unavailable();
        }
    }

    // 토큰을 알고 있어도 다른 계정에서 재사용할 수 없다.
    private void requireTicket(long user, UUID generation) {
        if (ticket == null || owner != user || !ticket.generation().equals(generation)) {
            throw new ScreenProblem(HttpStatus.CONFLICT, "MODEL_REPLACED");
        }
    }

    // 해제에 실패해도 기존 세대의 추론을 재개하지 않는다.
    private void unload() {
        ticket = null;
        owner = 0;
        engine.stop();
        lease.release();
    }
}
