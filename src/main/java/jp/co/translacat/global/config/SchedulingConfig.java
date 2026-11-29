package jp.co.translacat.global.config;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.SchedulingAwareRunnable;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.config.TaskManagementConfigUtils;

/** 일반 BE의 기존 주기 작업을 등록하고 대기 인스턴스의 실행 시점을 제어한다. */
@Configuration(proxyBeanMethods = false)
public class SchedulingConfig {

    // 일반 기동은 Spring 기본 등록기를 그대로 쓰고 교체용 인스턴스만 활성 파일을 확인한다.
    @Bean(name = TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME)
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static ScheduledAnnotationBeanPostProcessor scheduledAnnotationProcessor(
            @Value("${translacat.be.scheduler-activation-file:}") String activationFile) {
        if (activationFile.isBlank()) {
            return new ScheduledAnnotationBeanPostProcessor();
        }

        // 운영자가 관리하는 절대 경로의 일반 파일만 활성 신호로 사용할 수 있다.
        Path marker = Path.of(activationFile);
        if (!marker.isAbsolute()) {
            throw new IllegalArgumentException("Scheduler activation file requires an absolute path");
        }

        return new ScheduledAnnotationBeanPostProcessor() {
            @Override
            protected Runnable createRunnable(Object target, Method method, @Nullable String qualifier) {
                Runnable callback = super.createRunnable(target, method, qualifier);
                return new StandbyScheduledRunnable(marker, callback, qualifier);
            }
        };
    }

    // 스케줄 자체와 이름 지정은 유지하고 실제 메서드 호출 직전에만 활성 상태를 검사한다.
    private record StandbyScheduledRunnable(Path marker, Runnable callback, @Nullable String qualifier)
            implements SchedulingAwareRunnable {

        @Override
        public void run() {
            if (Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
                callback.run();
            }
        }

        @Override
        @Nullable
        public String getQualifier() {
            return qualifier;
        }

        @Override
        public String toString() {
            return callback.toString();
        }
    }
}
