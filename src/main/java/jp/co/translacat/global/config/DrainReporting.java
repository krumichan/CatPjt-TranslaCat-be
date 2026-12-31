package jp.co.translacat.global.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.ServletRequestEvent;
import jakarta.servlet.ServletRequestListener;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.web.servlet.ServletListenerRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 관리형 인스턴스에서만 배포 도구의 일회성 확인 번호에 로컬 파일로 응답한다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "translacat.runtime", name = "drain-report-enabled", havingValue = "true")
public class DrainReporting {
    private static final Duration PROBE_LIMIT = Duration.ofSeconds(30);
    private final Instant started = Instant.now();
    private final long startedNanos = System.nanoTime();
    private final RuntimeActivity activity;
    private final ObjectProvider<LocalDrainState> signals;
    private final ObjectProvider<HikariDataSource> pools;
    private final ObjectProvider<ThreadPoolTaskExecutor> executors;
    private final String instance = UUID.randomUUID().toString();
    private final ObjectMapper mapper = new ObjectMapper();
    private final ScheduledExecutorService reporter =
            Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("core-drain-report").factory());
    private Path directory;
    private String lastProbe;
    private Instant lastObserved = started;

    // 관리형 처리기가 없으면 기동에 실패한다. 업무 빈은 웹 서버 준비 이후에만 조회한다.
    DrainReporting(RuntimeActivity activity, ObjectProvider<LocalDrainState> signals,
            ObjectProvider<HikariDataSource> pools, ObjectProvider<ThreadPoolTaskExecutor> executors) {
        this.activity = activity;
        this.signals = signals;
        this.pools = pools;
        this.executors = executors;
    }

    // 요청이 웹 컨텍스트에 들어온 순간부터 비동기 응답의 실제 종료까지 컨테이너 수명으로 센다.
    @Bean
    ServletListenerRegistrationBean<ServletRequestListener> drainRequests() {
        return new ServletListenerRegistrationBean<>(new ServletRequestListener() {
            @Override
            public void requestInitialized(ServletRequestEvent event) {
                activity.entered();
            }

            @Override
            public void requestDestroyed(ServletRequestEvent event) {
                activity.left();
            }
        });
    }

    // JVM 전용 임시 경로만 사용한다. 직전 프로세스의 응답을 덮어쓰지 않는다.
    @EventListener(ApplicationReadyEvent.class)
    void start() throws IOException {
        directory = Files.createTempDirectory("translacat-drain-" + activity.generation() + "-");
        reporter.scheduleWithFixedDelay(this::poll, 0, 500, TimeUnit.MILLISECONDS);
    }

    // 검사가 실패하면 새 응답을 쓰지 않는다. 운영자는 요청한 확인 번호와 응답의 일치 여부를 검증한다.
    private void poll() {
        try {
            Path challenge = activity.challenge();
            if (!Files.isRegularFile(challenge, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }

            // 재기동 전 확인 번호와 오래된 파일은 무시한다. 시계가 후퇴한 동안에도 새 성공을 발행하지 않는다.
            var attr = Files.readAttributes(challenge, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Instant now = Instant.now();
            if (now.isBefore(lastObserved)) {
                return;
            }
            lastObserved = now;
            if (!attr.isRegularFile() || attr.size() != 32 || !fresh(attr.lastModifiedTime().toInstant(), now)) {
                return;
            }

            String nonce = Files.readString(challenge);
            if (nonce.equals(lastProbe) || !nonce.matches("[0-9a-f]{32}")) {
                return;
            }

            // 응답을 완성한 후 같은 디렉터리 안에서만 원자 교체한다.
            byte[] data = mapper.writeValueAsBytes(sample(nonce));
            var check = Files.readAttributes(challenge, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Instant finished = Instant.now();
            if (!check.isRegularFile() || check.size() != 32 || !check.lastModifiedTime().equals(attr.lastModifiedTime())
                    || finished.isBefore(now) || !fresh(check.lastModifiedTime().toInstant(), finished)
                    || !nonce.equals(Files.readString(challenge))) {
                return;
            }
            Path next = Files.createTempFile(directory, "reply-", ".tmp");
            try {
                Files.write(next, data);
                Files.move(next, directory.resolve("status.json"),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                lastProbe = nonce;
            } finally {
                Files.deleteIfExists(next);
            }
        } catch (IOException | RuntimeException unavailable) {
            // 기존 응답에는 이전 번호가 남는다. 내부 경로와 예외 내용을 업무 로그에 남기지 않는다.
        }
    }

    // 호스트가 같은 파일시스템에서 갱신한 이번 기동 이후의 짧은 확인 창만 허용한다.
    private boolean fresh(Instant written, Instant now) {
        return !written.isBefore(started) && !written.isAfter(now)
                && Duration.between(written, now).compareTo(PROBE_LIMIT) < 0;
    }

    // 공유 작업, 별도 실행기, 요청, JVM별 상태에 대한 시점별 관측을 분리한다. 최종 종료 판정을 대신하지 않는다.
    private Report sample(String nonce) {
        RuntimeActivity.Counts before = activity.counts();
        var local = new EnumMap<LocalDrainState.Kind, Boolean>(LocalDrainState.Kind.class);
        signals.forEach(signal -> local.merge(signal.drainKind(), signal.hasLocalState(), Boolean::logicalOr));

        // 확인 수단이 없는 경우에는 0으로 보고하지 않는다. 연결 대기와 응답 뒤에 남는 실행도 구분한다.
        HikariDataSource source = pools.getIfUnique();
        var pool = source == null ? null : source.getHikariPoolMXBean();
        int borrowed = pool == null ? -1 : pool.getActiveConnections();
        int waiting = pool == null ? -1 : pool.getThreadsAwaitingConnection();
        var workers = executors.stream().toList();
        int active = workers.stream().mapToInt(ThreadPoolTaskExecutor::getActiveCount).sum();
        int queued = workers.stream().mapToInt(ThreadPoolTaskExecutor::getQueueSize).sum();

        var after = activity.counts();
        long uptimeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        return new Report(nonce, instance, activity.generation(), uptimeMillis, before.equals(after), after, local,
                borrowed, waiting, workers.size(), active, queued);
    }

    // 웹 요청과 예약 실행기에는 중지 신호를 보내지 않는다.
    @PreDestroy
    void close() throws IOException, InterruptedException {
        reporter.shutdown();
        if (reporter.awaitTermination(2, TimeUnit.SECONDS) && directory != null) {
            Files.deleteIfExists(directory.resolve("status.json"));
            Files.deleteIfExists(directory);
        }
    }

    /** 이 기동에서 만든 인스턴스 전용 상태 파일의 위치를 반환한다. */
    public Path status() {
        return directory.resolve("status.json");
    }

    private record Report(String nonce, String instance, String generation, long uptimeMillis, boolean stable,
                          RuntimeActivity.Counts counts, Map<LocalDrainState.Kind, Boolean> local,
                          int borrowed, int waiting, int executors, int active, int queued) {}
}
