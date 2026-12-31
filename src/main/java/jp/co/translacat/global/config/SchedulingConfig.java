package jp.co.translacat.global.config;

import jp.co.translacat.domain.voice.websocket.service.VoiceConnectionRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;
import org.springframework.scheduling.SchedulingAwareRunnable;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.config.TaskManagementConfigUtils;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;

/** 기본 동작을 유지하고 병렬 배포에서만 공용 예약과 JVM별 음성 연결 관리를 구분한다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
        prefix = "translacat.runtime",
        name = "scheduling-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class SchedulingConfig {
    // 관리형 세대에서만 실행기와 로컬 확인기가 같은 상태를 공유한다.
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    @ConditionalOnProperty(prefix = "translacat.runtime", name = "scheduling-mode", havingValue = "managed")
    static RuntimeActivity runtimeActivity(Environment environment) {
        return new RuntimeActivity(
                Path.of(environment.getRequiredProperty("translacat.runtime.scheduler-owner-file")),
                environment.getRequiredProperty("translacat.runtime.scheduler-generation"));
    }

    // Spring 기본 처리기 이름을 유지해 기본 실행기와 OCR·게시판 전용 실행기가 그대로 선택되게 한다.
    @Bean(name = TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME)
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static ScheduledAnnotationBeanPostProcessor scheduledTasks(
            Environment environment, ObjectProvider<RuntimeActivity> activity) {
        // 인프라 빈이므로 애플리케이션 빈 후처리 이전에도 읽을 수 있는 환경에서 직접 확인한다.
        String mode = environment.getProperty("translacat.runtime.scheduling-mode", "normal");
        String generation = environment.getProperty("translacat.runtime.scheduler-generation", "");
        String ownerFile = environment.getProperty("translacat.runtime.scheduler-owner-file", "");
        if ("normal".equals(mode) && generation.isEmpty() && ownerFile.isEmpty()) {
            return new ScheduledAnnotationBeanPostProcessor();
        }

        // 설정 일부가 누락된 후보가 기본 실행자로 바뀌는 것을 막는다.
        Path owner = Path.of(ownerFile);
        if (!"managed".equals(mode) || !generation.matches("[a-zA-Z0-9_-]{8,96}")
                || !owner.isAbsolute() || owner.getParent() == null || !Files.isDirectory(owner.getParent())) {
            throw new IllegalArgumentException("Invalid managed scheduling configuration");
        }
        return new ManagedSchedules(activity.getObject());
    }

    // 배포 도구가 소유를 회수한 뒤에도 진행 중인 작업은 스스로 마치도록 둔다.
    private static final class ManagedSchedules extends ScheduledAnnotationBeanPostProcessor {
        private final RuntimeActivity activity;

        private ManagedSchedules(RuntimeActivity activity) {
            this.activity = activity;
        }

        @Override
        protected Runnable createRunnable(Object target, Method method, String qualifier) {
            Runnable task = super.createRunnable(target, method, qualifier);
            if (target instanceof VoiceConnectionRegistry && method.getName().equals("closeWithdrawnAccounts")) {
                return task;
            }

            // 실제 호출 시점에 소유자를 확인한다. 기존에 시작한 요청과 작업에는 취소 신호를 보내지 않는다.
            return new SchedulingAwareRunnable() {
                @Override
                public String getQualifier() {
                    return qualifier;
                }

                @Override
                public void run() {
                    activity.runScheduled(task);
                }
            };
        }
    }
}
