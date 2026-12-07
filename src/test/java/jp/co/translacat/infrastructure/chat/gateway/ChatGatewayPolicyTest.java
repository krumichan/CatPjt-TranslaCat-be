package jp.co.translacat.infrastructure.chat.gateway;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;

import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChatGatewayPolicyTest {
    // 서비스 주소가 올바른 상류의 origin 형식이 아니면 설정 단계에서 거부하는지 확인한다.
    @ParameterizedTest
    @ValueSource(strings = {"http://upstream.invalid", "http://127.0.0.2", "https://user:secret@upstream.invalid",
                         "https://upstream.invalid/path", "https://upstream.invalid?q=1", "https://upstream.invalid#x",
                         "file:///tmp", "//upstream.invalid"})
    void untrustedOrNonOriginTargetIsRejected(String url) {
        // 정상 기준의 나머지 설정은 유지해 상류 URL 정책만 검사한다.
        var options = options();
        options.setBaseUrl(url);

        // 실행 / 검증
        assertThatThrownBy(() -> new ChatGatewayTarget(options))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("secret");
    }

    // 운영 상류는 HTTPS를 사용하고 요청의 경로와 쿼리로 대상 호스트를 선택할 수 없어야 한다.
    @Test
    void productionRequiresHttpsAndPublicInputCannotChooseAnotherOrigin() {
        // 준비
        var options = options();
        options.setEnvironment("Production");
        assertThatThrownBy(() -> new ChatGatewayTarget(options)).isInstanceOf(IllegalStateException.class);

        // 운영 HTTP 설정이 거부된 것을 확인한 다음 HTTPS 대상을 만들어 URL 조합을 검사한다.
        options.setBaseUrl("https://chat.internal.invalid/");
        var target = new ChatGatewayTarget(options);

        // 실행 / 검증
        assertThat(target.httpUri("/api/v1/chat/rooms", "next=https://evil.invalid").toString())
                .isEqualTo("https://chat.internal.invalid/api/v1/chat/rooms?next=https://evil.invalid");
        assertThat(target.webSocketUri().toString()).isEqualTo("wss://chat.internal.invalid/ws/chat");
        assertThatThrownBy(() -> target.httpUri("//evil.invalid", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> target.httpUri("/api/v1/auth/login", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // 게이트웨이 서명 키의 입력이 허용 범위 밖일 때 서비스 자격 발급기가 생성되지 않아야 한다.
    @ParameterizedTest
    @ValueSource(ints = {0, 31, 129})
    void missingOrInvalidSigningKeyCannotStartGateway(int keySize) {
        // 유효한 나머지 설정과 합성 키 길이만 바꾼 입력으로 생성 경계를 검사한다.
        var options = options();
        options.setSecretBase64(Base64.getEncoder().encodeToString(new byte[keySize]));

        // 실행 / 검증
        assertThatThrownBy(() -> new ChatGatewayTokenIssuer(options, Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class);
    }

    // 활성화 플래그 값과 관계없이 Spring 컴포넌트 검색이 Core 연동·공통 사용자·게이트웨이 구성을 찾는지 확인한다.
    @ParameterizedTest
    @ValueSource(strings = {"missing", "false", "true"})
    void everyModeHasNoLegacyComponentsAndPreservesCoreAndSharedUsers(String enabled) {
        // 해당 플래그만 포함한 격리 스캔을 수행한 뒤 발견되어야 할 클래스와 빠져야 할 클래스를 대조한다.
        Set<String> components = scan(enabled);

        // 실행 / 검증: 실제 class metadata를 검색한다. JPA repository factory/DB startup 검증으로 보고하지 않는다.
        assertThat(components)
                .noneMatch(name
                        -> name.startsWith("jp.co.translacat.domain.chat.")
                                || name.startsWith("jp.co.translacat.batch.chat.")
                                || name.startsWith("jp.co.translacat.infrastructure.redis.")
                                || name.startsWith("jp.co.translacat.infrastructure.chat.ai.")
                                || name.startsWith("jp.co.translacat.infrastructure.chat.translation."));
        assertThat(components).doesNotContain("jp.co.translacat.global.config.WebSocketConfig");
        assertThat(components)
                .contains("jp.co.translacat.infrastructure.chat.core.ChatCoreIdentityController",
                        "jp.co.translacat.global.security.MyUserDetailsService");
        assertThat(components)
                .contains("jp.co.translacat.infrastructure.chat.gateway.ChatGatewayConfiguration",
                        "jp.co.translacat.infrastructure.chat.gateway.ChatGatewaySecurity")
                .doesNotContain("jp.co.translacat.infrastructure.chat.gateway.ChatGatewayDisabledSecurity");
    }

    // 컴파일 결과의 클래스 경로에 이전 채팅 처리기와 Redis 의존성이 남아 있지 않은지 확인한다.
    @Test
    void compiledClasspathContainsNoOldBusinessBrokerOrRedisClient() throws Exception {
        // 실행 중인 서비스 대신 테스트 JVM의 리소스와 클래스 로더를 확인한다.
        var resources = new PathMatchingResourcePatternResolver();
        var loader = getClass().getClassLoader();

        // 실행 / 검증
        assertThat(resources.getResources("classpath*:jp/co/translacat/domain/chat/**/*.class")).isEmpty();
        assertThat(resources.getResources("classpath*:jp/co/translacat/batch/chat/**/*.class")).isEmpty();
        assertThat(resources.getResources("classpath*:jp/co/translacat/infrastructure/redis/**/*.class")).isEmpty();
        assertThat(ClassUtils.isPresent("jp.co.translacat.global.config.WebSocketConfig", loader)).isFalse();
        assertThat(ClassUtils.isPresent("org.springframework.data.redis.core.StringRedisTemplate", loader)).isFalse();
    }

    // 호스트 환경을 제외하고 해당 플래그만 적용한 Spring 컴포넌트 클래스 이름을 반환한다.
    private static Set<String> scan(String enabled) {
        var environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        if (!enabled.equals("missing")) {
            environment.getPropertySources().addFirst(
                    new MapPropertySource("synthetic", Map.of("chat.gateway.enabled", enabled)));
        }

        // 시험할 속성을 고정한 뒤 검색기를 만들고 컴포넌트 어노테이션을 기준으로 필터링한다.
        var scanner = new ClassPathScanningCandidateComponentProvider(false, environment);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Component.class));
        return scanner.findCandidateComponents("jp.co.translacat")
                .stream()
                .map(item -> item.getBeanClassName())
                .collect(Collectors.toSet());
    }

    // 각 정책 테스트가 개별 입력만 바꿀 수 있도록 정상 합성 게이트웨이 설정을 새로 만든다.
    private static ChatGatewayProperties options() {
        var options = new ChatGatewayProperties();
        options.setEnvironment("Development");
        options.setBaseUrl("http://127.0.0.1:5090");
        options.setSecretBase64(Base64.getEncoder().encodeToString(new byte[64]));
        return options;
    }
}
