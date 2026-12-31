package jp.co.translacat.global.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/** 한 세대의 공용 예약과 그 예약이 넘긴 하위 실행, 컨테이너의 HTTP 요청을 센다. */
public final class RuntimeActivity {
    private static final ThreadLocal<RuntimeActivity> CURRENT = new ThreadLocal<>();

    private final Path owner;
    private final String generation;
    private long accepted;
    private long requests;
    private int scheduled;
    private int submitted;
    private int activeRequests;

    // 관리형 설정에서만 생성하며 등록된 처리기와 같은 세대·소유 파일을 참조한다.
    RuntimeActivity(Path owner, String generation) {
        this.owner = owner;
        this.generation = generation;
    }

    // 같은 잠금 안에서 소유자를 확인하고 실행을 등록해 회수 직전 수락한 작업이 관측에서 빠지지 않게 한다.
    private synchronized boolean reserve() {
        if (ownership() != Ownership.OWNED) {
            return false;
        }
        scheduled++;
        accepted++;
        return true;
    }

    // 공용 예약만 감싼다. 실제 사용자 작업 중에는 상태 확인 잠금을 소유하지 않는다.
    void runScheduled(Runnable callback) {
        if (!reserve()) {
            return;
        }

        RuntimeActivity previous = CURRENT.get();
        CURRENT.set(this);
        try {
            callback.run();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
            synchronized (this) {
                scheduled--;
            }
        }
    }

    /**
     * 예약 콜백에서 넘긴 별도 실행을 제출 전부터 종료까지 집계한다.
     * @param executor 원래의 실행기. 제출 거절과 실행 예외는 그대로 호출자에게 전달한다.
     * @param job 기존 작업. 일반 모드에서는 감싸지 않고 제출한다.
     */
    public static void submit(Executor executor, Runnable job) {
        RuntimeActivity scope = CURRENT.get();
        if (scope == null) {
            executor.execute(job);
            return;
        }

        // 동기 실행기에서 작업이 예외를 던져도 제출 실패와 중복으로 해제하지 않는다.
        var released = new AtomicBoolean();
        synchronized (scope) {
            scope.submitted++;
        }
        try {
            executor.execute(() -> {
                try {
                    job.run();
                } finally {
                    scope.finish(released);
                }
            });
        } catch (RuntimeException | Error failure) {
            scope.finish(released);
            throw failure;
        }
    }

    // 대기 또는 실행 중이었던 하위 작업 하나의 소유만 반납한다.
    private synchronized void finish(AtomicBoolean released) {
        if (released.compareAndSet(false, true)) {
            submitted--;
        }
    }

    // DispatcherServlet 외부에서 끝나는 인증 거부와 연결 요청도 포함한다.
    synchronized void entered() {
        requests++;
        activeRequests++;
    }

    // 요청 본문과 식별자는 보관하지 않는다. 불일치 시 음수도 그대로 드러낸다.
    synchronized void left() {
        activeRequests--;
    }

    // 다른 상태 제공자를 읽는 동안 새 요청이나 작업이 들어온 경우 누계 변화로 판별한다.
    synchronized Counts counts() {
        return new Counts(ownership(), accepted, scheduled, submitted, requests, activeRequests);
    }

    // 소유 정보는 누락과 판독 불능을 구분한다. 둘 다 공용 작업은 받지 않는다.
    private Ownership ownership() {
        try {
            var attributes = Files.readAttributes(owner, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.size() > 97) {
                return Ownership.UNKNOWN;
            }

            String value = Files.readString(owner);
            if (generation.equals(value) || (generation + "\n").equals(value)) {
                return Ownership.OWNED;
            }
            return value.matches("[a-zA-Z0-9_-]{8,96}\\n?") ? Ownership.OTHER : Ownership.UNKNOWN;
        } catch (NoSuchFileException missing) {
            return Files.isDirectory(owner.getParent()) ? Ownership.ABSENT : Ownership.UNKNOWN;
        } catch (IOException | SecurityException unavailable) {
            return Ownership.UNKNOWN;
        }
    }

    // 읽기 전용 소유 파일의 옆에 배포 도구가 세대별로 새 확인 번호를 둔다.
    Path challenge() {
        return owner.resolveSibling(owner.getFileName() + ".probe-" + generation);
    }

    String generation() {
        return generation;
    }

    enum Ownership { OWNED, ABSENT, OTHER, UNKNOWN }

    record Counts(Ownership ownership, long accepted, int scheduled, int submitted,
                  long requests, int activeRequests) {}
}
