package jp.co.translacat.infrastructure.chat.gateway;

import jp.co.translacat.infrastructure.chat.core.ChatCoreIdentityProperties;
import jp.co.translacat.infrastructure.languagelearning.client.config.LanguageLearningClientProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.PropertiesPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.FileSystemResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ChatGatewaySettingsBindingTest {
    @TempDir Path directory;

    // 합성 환경 변수에서 게이트웨이와 Core 두 방향의 기대 프로퍼티가 각자 바인딩되는지 확인한다.
    @Test
    void canonicalRelaxedEnvironmentKeysBindBothDirections() {
        // 준비: 실제 process 환경이나 운영 키를 읽지 않고 Spring의 실제 환경변수 property source를 사용한다.
        String synthetic = Base64.getEncoder().encodeToString(new byte[64]);
        var environment = environment(Map.of("CHAT_GATEWAY_BASEURL", "https://chat.internal.invalid",
                "CHAT_GATEWAY_ENVIRONMENT", "Production", "CHAT_GATEWAY_SECRETBASE64", synthetic,
                "CHAT_CORE_IDENTITY_ENVIRONMENT", "Production", "CHAT_CORE_IDENTITY_SECRETBASE64", synthetic));

        // 실행
        var gateway = Binder.get(environment).bind("chat.gateway", ChatGatewayProperties.class).get();
        var core = Binder.get(environment).bind("chat.core.identity", ChatCoreIdentityProperties.class).get();

        // 해석된 주소와 환경을 확인하고 두 설정 객체가 의도한 합성 키를 읽었는지 대조한다.
        assertThat(gateway.getBaseUrl()).isEqualTo("https://chat.internal.invalid");
        assertThat(gateway.getEnvironment()).isEqualTo("Production");
        assertThat(gateway.getSecretBase64()).isEqualTo(synthetic);
        assertThat(core.getEnvironment()).isEqualTo("Production");
        assertThat(core.getSecretBase64()).isEqualTo(synthetic);
    }

    // 외부 프로퍼티의 자리표시자를 환경 변수로 해석하고 누락 키는 빈 설정으로 유지하는지 확인한다.
    @Test
    void externalPropertiesResolveExplicitTemplatePlaceholders() throws Exception {
        // 준비: Spring 표준 외부 properties/placeholder를 사용하며 별도 secret loader를 만들지 않는다.
        var path = directory.resolve("chat-internal.properties");
        Files.writeString(path, """
                chat.gateway.base-url=${CHAT_GATEWAY_BASE_URL:}
                chat.gateway.environment=${CHAT_RUNTIME_ENVIRONMENT:Development}
                chat.core.identity.environment=${CHAT_RUNTIME_ENVIRONMENT:Development}
                """);
        var environment = environment(Map.of(
                "CHAT_GATEWAY_BASE_URL", "https://chat.internal.invalid", "CHAT_RUNTIME_ENVIRONMENT", "Production"));
        // 임시 파일을 먼저 만든 후 같은 환경에 읽어 들여 표준 바인더가 치환하도록 한다.
        new PropertiesPropertySourceLoader()
                .load("external", new FileSystemResource(path))
                .forEach(source -> environment.getPropertySources().addLast(source));

        // 실행
        var gateway = Binder.get(environment).bind("chat.gateway", ChatGatewayProperties.class).get();
        var core = Binder.get(environment).bind("chat.core.identity", ChatCoreIdentityProperties.class).get();

        // 검증
        assertThat(gateway.getBaseUrl()).isEqualTo("https://chat.internal.invalid");
        assertThat(gateway.getEnvironment()).isEqualTo("Production");
        assertThat(core.getEnvironment()).isEqualTo("Production");
        assertThat(gateway.getSecretBase64()).isNull();
        assertThat(core.getSecretBase64()).isNull();
    }

    // 언어 학습 내부 서명 설정은 언어 학습 설정에만 적용되고 CHAT 두 방향의 키를 채우지 않아야 한다.
    @Test
    void languageLearningEnvironmentKeyBindsOnlyItsOwnConsumer() {
        // 준비: LL 키는 별도 계약이며 CHAT 방향키나 사용자 JWT로 복사하지 않는다.
        String synthetic = Base64.getEncoder().encodeToString(new byte[48]);
        var environment = environment(Map.of("LANGUAGELEARNING_URL", "http://127.0.0.1:18766",
                "LANGUAGELEARNING_INTERNALJWT_SECRETBASE64", synthetic, "LANGUAGELEARNING_INTERNALJWT_ISSUER",
                "translacat-be", "LANGUAGELEARNING_INTERNALJWT_AUDIENCE", "translacat-ll"));

        // 실행: 단순 대문자 치환을 가정하지 않고 Spring 실제 relaxed binding으로 확인한다.
        var learning = Binder.get(environment).bind("language-learning", LanguageLearningClientProperties.class).get();
        var gateway = Binder.get(environment).bindOrCreate("chat.gateway", ChatGatewayProperties.class);
        var core = Binder.get(environment).bindOrCreate("chat.core.identity", ChatCoreIdentityProperties.class);

        // 언어 학습 설정이 모의 입력을 읽었는지 확인한 뒤 CHAT 쪽에 키가 생기지 않았는지 검사한다.
        assertThat(learning.getUrl()).isEqualTo("http://127.0.0.1:18766");
        assertThat(learning.getInternalJwt().getSecretBase64()).isEqualTo(synthetic);
        assertThat(learning.getInternalJwt().getIssuer()).isEqualTo("translacat-be");
        assertThat(learning.getInternalJwt().getAudience()).isEqualTo("translacat-ll");
        assertThat(gateway.getSecretBase64()).isNull();
        assertThat(core.getSecretBase64()).isNull();
    }

    // 호스트 속성을 제거한 Spring 환경에 전달된 합성 환경 변수만 추가해 반환한다.
    private static StandardEnvironment environment(Map<String, Object> values) {
        var result = new StandardEnvironment();
        result.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        result.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);

        // 기존 입력을 제거한 뒤 합성 환경 변수를 등록해 테스트가 호스트 설정을 상속하지 않게 한다.
        result.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, values));
        return result;
    }
}
