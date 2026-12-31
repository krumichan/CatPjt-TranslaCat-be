package jp.co.translacat.global.config;

import jp.co.translacat.domain.voice.websocket.service.VoiceConnectionRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.SchedulingAwareRunnable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** 두 컨텍스트에서 동일한 설정 파일을 읽어 공용 예약과 각 JVM의 연결 관리를 분리한다. */
class ManagedSchedulingTest {
    @TempDir
    Path directory;

    // 준비. 다른 실행기가 작업을 먼저 실행하지 않도록 긴 최초 지연을 사용한다.
    private ApplicationContextRunner runner(String generation) {
        return new ApplicationContextRunner()
                .withUserConfiguration(SchedulingConfig.class)
                .withPropertyValues(
                        "translacat.runtime.scheduling-mode=managed",
                        "translacat.runtime.scheduler-generation=" + generation,
                        "translacat.runtime.scheduler-owner-file=" + directory.resolve("owner"))
                .withBean("cameraOcrScheduler", ThreadPoolTaskScheduler.class)
                .withBean(SharedWork.class)
                .withBean(VoiceWork.class);
    }

    // 두 세대가 같은 파일을 관찰한다. 원본 파일을 덮어쓰는 중간 상태를 만들지 않는다.
    private void publish(String value) throws IOException {
        Path next = Files.writeString(directory.resolve("next"), value);
        Files.move(next, directory.resolve("owner"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    // 주기 대기 없이 Spring이 등록한 실제 콜백과 스케줄러 선택자를 확인한다.
    private void tick(ScheduledAnnotationBeanPostProcessor tasks) {
        var callbacks = tasks.getScheduledTasks().stream().map(task -> task.getTask().getRunnable()).toList();
        assertThat(callbacks).hasSize(2).anyMatch(callback -> callback instanceof SchedulingAwareRunnable named
                && "cameraOcrScheduler".equals(named.getQualifier()));
        callbacks.forEach(Runnable::run);
    }

    // 소유자가 없거나 값이 손상되면 공용 작업을 막고, 어느 세대도 자기 음성 연결 관리를 멈추지 않는다.
    @Test
    void handsOffAndRollsBackWithoutDisablingLocalVoiceChecks() {
        runner("blue_001").run(blue -> runner("green_01").run(green -> {
            // 준비
            var first = blue.getBean(ScheduledAnnotationBeanPostProcessor.class);
            var second = green.getBean(ScheduledAnnotationBeanPostProcessor.class);

            // 실행과 검증. 파일 부재, 활성화, 해제, 후보로 전환, 복귀 순서로 확인한다.
            tick(first);
            tick(second);
            int blueCount = 0;
            int greenCount = 0;
            for (String owner : new String[] {"blue_001", "invalid", "green_01\n", "green_01\nblue_001", "blue_001"}) {
                publish(owner);
                tick(first);
                tick(second);
                if ("blue_001".equals(owner)) {
                    blueCount++;
                }
                if ("green_01\n".equals(owner)) {
                    greenCount++;
                }
                assertThat(blue.getBean(SharedWork.class).runs.get()).isEqualTo(blueCount);
                assertThat(green.getBean(SharedWork.class).runs.get()).isEqualTo(greenCount);
            }
            assertThat(blue.getBean(VoiceWork.class).runs.get()).isEqualTo(6);
            assertThat(green.getBean(VoiceWork.class).runs.get()).isEqualTo(6);
        }));
    }

    // 세대나 소유권 설정 일부가 빠지면 새 인스턴스의 준비 성공을 허용하지 않는다.
    @Test
    void rejectsIncompleteGeneration() {
        runner("").run(context -> assertThat(context).hasFailed());
        runner("green_01").withPropertyValues("translacat.runtime.scheduling-mode=normal")
                .run(context -> assertThat(context).hasFailed());
    }

    static final class SharedWork {
        private final AtomicInteger runs = new AtomicInteger();

        // 명시한 실행기가 기존 선택자를 받는지 확인한다.
        @Scheduled(scheduler = "cameraOcrScheduler", initialDelay = 600000, fixedDelay = 600000)
        void tick() {
            runs.incrementAndGet();
        }
    }

    static final class VoiceWork extends VoiceConnectionRegistry {
        private final AtomicInteger runs = new AtomicInteger();

        @Override
        @Scheduled(initialDelay = 600000, fixedDelay = 600000)
        public void closeWithdrawnAccounts() {
            runs.incrementAndGet();
        }
    }
}
