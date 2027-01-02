package jp.co.translacat.domain.screentranslation;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 공용 예약 또는 하나의 전용 화면 인스턴스 중 선택한 곳에서만 사용량을 정리한다. */
@Component
@ConditionalOnProperty(prefix = "translacat.screen-ai", name = "enabled", havingValue = "true")
final class ScreenUsageMaintenance {
    private final ScreenTranslationUsage usage;
    private final boolean dedicated;
    private final ScheduledExecutorService worker;
    private final Path file;
    private FileChannel channel;
    private FileLock lock;

    // 전용 인스턴스가 일반 계정 접수와 공용 예약에 참여하지 않도록 모드를 교차 검사한다.
    ScreenUsageMaintenance(ScreenTranslationUsage usage, Environment environment) {
        this.usage = usage;
        dedicated = environment.getProperty("translacat.screen-ai.dedicated", Boolean.class, false);
        boolean shared = environment.getProperty("translacat.runtime.scheduling-enabled", Boolean.class, true);
        boolean cleanup = environment.getProperty("translacat.screen-ai.cleanup-enabled", Boolean.class, false);
        if (shared == dedicated || cleanup == dedicated) {
            throw new IllegalStateException("Inconsistent screen cleanup ownership");
        }

        file = dedicated ? Path.of(environment.getRequiredProperty("translacat.screen-ai.lock-file")) : null;
        worker = dedicated ? Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("screen-usage-cleanup").factory()) : null;
    }

    // 전용 인스턴스는 공유 경로에서 단독 소유권을 얻은 뒤에만 요청을 받는다.
    @PostConstruct
    void start() throws IOException {
        if (!dedicated) {
            return;
        }
        if (!file.isAbsolute()) {
            throw new IllegalArgumentException("Absolute cleanup lock file required");
        }

        channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            lock = channel.tryLock();
            if (lock == null) {
                throw new IllegalStateException("Screen cleanup already owned");
            }
            usage.purgeWithdrawn();
            usage.purge();
            worker.scheduleWithFixedDelay(this::sweep, 30, 30, TimeUnit.SECONDS);
        } catch (RuntimeException | IOException failure) {
            channel.close();
            throw failure;
        }
    }

    // 일시적인 DB 문제로 이후의 탈퇴 정리까지 중지되지 않도록 다음 주기에 재검사한다.
    private void sweep() {
        if (!lock.isValid()) {
            return;
        }
        try {
            usage.purgeWithdrawn();
            usage.purge();
        } catch (RuntimeException failure) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Screen cleanup deferred");
        }
    }

    // 관리형 서버는 기존 세대 소유권 검사와 실행 도중의 교체 보호를 그대로 따른다.
    @Scheduled(fixedDelay = 3_600_000, initialDelay = 300_000)
    void scheduledCleanup() {
        if (!dedicated) {
            usage.purgeWithdrawn();
            usage.purge();
        }
    }

    // 진행 중인 정리가 끝나기 전에는 파일 잠금을 넘기지 않는다.
    @PreDestroy
    void close() throws IOException, InterruptedException {
        if (worker == null) {
            return;
        }
        worker.shutdown();
        if (worker.awaitTermination(30, TimeUnit.SECONDS) && channel != null) {
            channel.close();
        }
    }
}
