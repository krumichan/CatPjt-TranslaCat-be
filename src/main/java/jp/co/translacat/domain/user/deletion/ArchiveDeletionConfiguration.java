package jp.co.translacat.domain.user.deletion;

import java.net.URI;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** 보관 세대를 명시적으로 지정한 경우에만 기존 이미지 정리기와 교대한다. */
@Configuration(proxyBeanMethods = false)
class ArchiveDeletionConfiguration {
    private static final String PREFIX = "translacat.archive.image.";

    // 잘못된 설정으로 두 처리기가 모두 빠지거나 이전 작성자가 다시 켜지는 상태를 막는다.
    ArchiveDeletionConfiguration(Environment environment) {
        String enabled = environment.getProperty(PREFIX + "enabled", "false");
        boolean binding = environment.containsProperty(PREFIX + "origin")
                || environment.containsProperty(PREFIX + "key")
                || environment.containsProperty(PREFIX + "generation");
        if ("true".equalsIgnoreCase(enabled)) {
            if (!"false".equalsIgnoreCase(environment.getProperty("translacat.image-translation.enabled"))) {
                throw new IllegalStateException("Archive requires disabled image execution");
            }
        } else if (!"false".equalsIgnoreCase(enabled) || binding) {
            throw new IllegalStateException("Incomplete image archive configuration");
        }
    }

    // 원격 단계로 교대할 때만 접속 정보 세 가지를 모두 필수로 읽는다.
    @Bean
    @ConditionalOnProperty(prefix = "translacat.archive.image", name = "enabled", havingValue = "true")
    ArchiveAccountDeletion imageArchiveDeletion(Environment environment) {
        return new ArchiveAccountDeletion(
                URI.create(environment.getRequiredProperty(PREFIX + "origin")),
                environment.getRequiredProperty(PREFIX + "key"),
                environment.getRequiredProperty(PREFIX + "generation"));
    }
}
