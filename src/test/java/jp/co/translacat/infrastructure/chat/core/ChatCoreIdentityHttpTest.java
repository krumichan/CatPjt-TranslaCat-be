package jp.co.translacat.infrastructure.chat.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.config.SecurityConfig;
import jp.co.translacat.global.logging.ApiLoggingFilter;
import jp.co.translacat.global.security.JWTService;
import jp.co.translacat.global.security.JwtFilter;
import jp.co.translacat.global.security.MyUserDetailsService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ChatCoreIdentityHttpTest {
    private static final byte[] KEY = randomKey();
    private static ServletWebServerApplicationContext context;
    private static UserRepository users;
    private static URI origin;
    private static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BODY = "{\"subject\":\"synthetic@example.invalid\",\"tokenUserId\":73}";

    // 격리된 HTTP 서버를 한 번 시작하고 실제 바인딩 포트와 모의 계정 저장소를 테스트에 연결한다.
    @BeforeAll
    static void startActualHttpServer() {
        context = createServer(KEY);
        users = context.getBean(UserRepository.class);
        origin = URI.create("http://127.0.0.1:" + context.getWebServer().getPort());
    }

    // 임시 서비스 키를 사용해 루프백의 임의 포트에 Spring 서버를 시작한다. 호출자가 컨텍스트를 닫는다.
    static ServletWebServerApplicationContext createServer(byte[] key) {
        // 준비: 기존 LL/DB/live 설정을 읽지 않는 독립 Spring server다. 실제 인증/filter/controller만 조립한다.
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("server.address", "127.0.0.1");
        properties.put("server.port", "0");
        properties.put("spring.main.banner-mode", "off");
        properties.put("logging.level.root", "OFF");
        properties.put("cors.allowed-origin", "http://localhost");
        properties.put("jwt.token.secret-key", Base64.getEncoder().encodeToString(randomKey()));
        properties.put("jwt.token.expired.access", "60000");
        properties.put("jwt.token.expired.refresh", "120000");
        properties.put("chat.core.identity.enabled", "true");
        properties.put("chat.core.identity.environment", "Development");
        properties.put("chat.core.identity.secret-base64", Base64.getEncoder().encodeToString(key));
        properties.put("spring.config.location", "optional:classpath:/chat-identity-isolated-test.properties");
        properties.put(
                "spring.config.additional-location", "optional:classpath:/chat-identity-isolated-test.properties");
        properties.put("spring.config.import", "optional:classpath:/chat-identity-isolated-test.properties");
        properties.put("spring.profiles.active", "chat-contract-test");

        // 격리 설정을 모두 고정한 다음에만 Spring을 실행해 기본 설정이 섞이지 않게 한다.
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(TestApplication.class)
                .run(properties.entrySet()
                                .stream()
                                .map(entry -> "--" + entry.getKey() + "=" + entry.getValue())
                                .toArray(String[] ::new));
    }

    @AfterAll
    static void stopServer() {
        if (context != null)
            context.close();
    }

    // 각 케이스 전에 이전 계정 응답과 호출 이력을 지우고 활성 계정 한 개를 다시 준비한다.
    @BeforeEach
    void prepareCurrentAccount() {
        // 준비: 계정 저장소만 합성이다. 기존 UserPrincipal의 현재 role/상태 계산을 그대로 사용한다.
        reset(users);
        User user = User.createLocalUser("synthetic@example.invalid", "unused-synthetic-password", "synthetic",
                Role.USER, "synthetic-public-id");
        user.setId(73L);
        when(users.findByEmail("synthetic@example.invalid")).thenReturn(Optional.of(user));
    }

    // 유효한 내부 요청에서 현재 계정 응답과 캐시 정책을 확인하고 쓰기 호출이 없음을 검증한다.
    @Test
    void realHttpPreservesIdentityContractAndOnlyReadsCurrentAccount() throws Exception {
        // 실행
        var response = post(token(claims(), KEY), BODY);

        // 응답의 필드와 현재 인증 상태를 검증한 다음 저장소에 조회만 발생했는지 확인한다.
        assertThat(response.statusCode()).isEqualTo(200);
        var json = JSON.readTree(response.body());
        assertThat(json.size()).isEqualTo(4);
        assertThat(json.path("userId").longValue()).isEqualTo(73);
        assertThat(json.path("email").textValue()).isEqualTo("synthetic@example.invalid");
        assertThat(json.path("role").textValue()).isEqualTo("ROLE_USER");
        assertThat(json.path("canAuthenticate").booleanValue()).isTrue();
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        verify(users).findByEmail("synthetic@example.invalid");
        verifyNoMoreInteractions(users);
    }

    // 계정의 현재 역할을 읽는지 확인한다. 준비 중 조회는 실제 요청 검증에서 제외한다.
    @Test
    void currentDatabaseRoleIsReturnedWithoutTrustingExternalRoleHeader() throws Exception {
        // 요청 전에 저장소의 역할을 바꾸고 준비 단계의 조회 호출을 초기화한다.
        var current = users.findByEmail("synthetic@example.invalid").orElseThrow();
        current.setAuthority(Role.ADMIN);
        clearInvocations(users);

        // 실행
        var response = post(token(claims(), KEY), BODY);

        // 현재 역할을 응답에서 확인하고 요청 시 계정 조회가 일어났는지 검증한다.
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(response.body()).path("role").textValue()).isEqualTo("ROLE_ADMIN");
        verify(users).findByEmail("synthetic@example.invalid");
        verifyNoMoreInteractions(users);
    }

    // 서비스 자격이 유효하지 않으면 응답을 401로 마무리하고 계정 저장소는 호출하지 않는다.
    @ParameterizedTest
    @ValueSource(strings = {"missing", "wrong-key", "issuer", "audience", "service", "use", "environment", "scope",
                         "extra-scope", "expired", "future-issued", "overlong", "missing-issued", "missing-expiry",
                         "zero-subject", "negative-subject", "leading-zero-subject", "overflow-subject", "algorithm"})
    void invalidServiceCredentialCannotQueryAnyAccount(String failure) throws Exception {
        // 정상 서비스 주장으로 시작해 각 경우에 필요한 인증 조건 하나를 바꾼다.
        var claims = claims();
        switch (failure) {
            case "issuer" -> claims.put("iss", "translacat-ll");
            case "audience" -> claims.put("aud", "translacat-ll");
            case "service" -> claims.put("service", "translacat-be");
            case "use" -> claims.put("tokenUse", "ll-internal");
            case "environment" -> claims.put("environment", "Production");
            case "scope" -> claims.put("scopes", List.of("settings:read"));
            case "extra-scope" -> claims.put("scopes", List.of("chat:identity:read", "chat:http"));
            case "expired" -> {
                claims.put("iat", Instant.now().minusSeconds(120).getEpochSecond());
                claims.put("exp", Instant.now().minusSeconds(6).getEpochSecond());
            }
            case "future-issued" -> claims.put("iat", Instant.now().plusSeconds(30).getEpochSecond());
            case "overlong" -> claims.put("exp", Instant.now().plusSeconds(121).getEpochSecond());
            case "missing-issued" -> claims.remove("iat");
            case "missing-expiry" -> claims.remove("exp");
            case "zero-subject" -> claims.put("sub", "0");
            case "negative-subject" -> claims.put("sub", "-73");
            case "leading-zero-subject" -> claims.put("sub", "073");
            case "overflow-subject" -> claims.put("sub", "9223372036854775808");
        }
        var credential = failure.equals("missing") ? null
                : failure.equals("algorithm")
                ? Jwts.builder().claims(claims).signWith(Keys.hmacShaKeyFor(KEY), Jwts.SIG.HS384).compact()
                : token(claims, failure.equals("wrong-key") ? randomKey() : KEY);

        // 실행
        var response = post(credential, BODY);

        // HTTP 거부와 함께 대상 주소가 노출되거나 계정 조회가 수행되지 않았는지 확인한다.
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).doesNotContain("synthetic@example.invalid");
        verifyNoInteractions(users);
    }

    // 서비스 자격이 유효해도 본문 계약을 위반하면 계정을 읽기 전에 400으로 응답해야 한다.
    @ParameterizedTest
    @ValueSource(strings = {"missing-id", "null-subject", "string-id", "duplicate-id", "oversize", "malformed",
                         "extra-field"})
    void malformedBodyIsBoundedBeforeAnyAccountLookup(String failure) throws Exception {
        // 각 케이스에 맞춰 정상 요청을 변형해 본문 검증 경계만 시험한다.
        String body = switch (failure) {
            case "missing-id" -> "{\"subject\":\"synthetic@example.invalid\"}";
            case "null-subject" -> "{\"subject\":null,\"tokenUserId\":73}";
            case "string-id" -> BODY.replace(":73", ":\"73\"");
            case "duplicate-id" -> BODY.replace("}", ",\"tokenUserId\":73}");
            case "oversize" -> " ".repeat(16 * 1024) + BODY;
            case "extra-field" -> BODY.replace("}", ",\"role\":\"ROLE_ADMIN\"}");
            default -> "{broken";
        };

        // 실행
        var response = post(token(claims(), KEY), body);

        // 검증
        assertThat(response.statusCode()).isEqualTo(400);
        verifyNoInteractions(users);
    }

    // 요청 계정과 서명된 계정이 다르면 계정 저장소 조회 전에 403으로 거부해야 한다.
    @Test
    void signedSubjectCannotRequestAnotherUserId() throws Exception {
        // 준비 / 실행
        var response = post(token(claims(), KEY), BODY.replace(":73", ":74"));

        // 검증
        assertThat(response.statusCode()).isEqualTo(403);
        verifyNoInteractions(users);
    }

    // 합성 계정이 사라진 상황에서 404를 반환하고 새 계정을 만들지 않는지 확인한다.
    @Test
    void absentOrMismatchedCurrentAccountIsNotCreated() throws Exception {
        // 준비
        when(users.findByEmail("synthetic@example.invalid")).thenReturn(Optional.empty());

        // 실행
        var response = post(token(claims(), KEY), BODY);

        // 검증
        assertThat(response.statusCode()).isEqualTo(404);
        verify(users).findByEmail("synthetic@example.invalid");
        verifyNoMoreInteractions(users);
    }

    // 계정 조회용 자격으로 등록되지 않은 내부 작업을 요청하면 보안 체인이 403으로 거부해야 한다.
    @Test
    void sameServiceTokenCannotReachOtherInternalOperation() throws Exception {
        // 준비
        var request = HttpRequest.newBuilder(origin.resolve("/internal/v1/chat/other"))
                              .header("Authorization", "Bearer " + token(claims(), KEY))
                              .GET()
                              .build();

        // 실행
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());

        // 검증
        assertThat(response.statusCode()).isEqualTo(403);
        verifyNoInteractions(users);
    }

    // 격리된 계정 조회 경로로 본문을 보낸다. 자격이 null인 경우 인증 헤더를 생략한다.
    private static HttpResponse<String> post(String token, String body) throws Exception {
        var request = HttpRequest.newBuilder(origin.resolve("/internal/v1/chat/identity"))
                              .header("Content-Type", "application/json")
                              .header("X-User-Id", "74")
                              .header("X-Role", "ROLE_ADMIN")
                              .POST(HttpRequest.BodyPublishers.ofString(body));

        // 헤더가 없는 케이스도 같은 HTTP 요청 경로를 쓰도록 토큰이 있을 때만 추가한다.
        if (token != null)
            request.header("Authorization", "Bearer " + token);
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    // 현재 시각으로 유효한 합성 계정 조회 클레임을 한 벌 생성한다. 각 테스트가 반환값을 수정할 수 있다.
    private static Map<String, Object> claims() {
        long now = Instant.now().getEpochSecond();
        var claims = new LinkedHashMap<String, Object>();
        claims.put("iss", "translacat-chat");
        claims.put("aud", "translacat-be");
        claims.put("sub", "73");
        claims.put("service", "translacat-chat");
        claims.put("tokenUse", "chat-identity");
        claims.put("environment", "Development");
        claims.put("scopes", List.of("chat:identity:read"));
        claims.put("iat", now);
        claims.put("exp", now + 120);
        return claims;
    }

    private static String token(Map<String, Object> claims, byte[] key) {
        return Jwts.builder().claims(claims).signWith(Keys.hmacShaKeyFor(key), Jwts.SIG.HS256).compact();
    }

    // 해당 테스트 실행에서 사용할 임의 서명 키를 생성한다.
    private static byte[] randomKey() {
        byte[] bytes = new byte[64];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
                                     UserDetailsServiceAutoConfiguration.class},
            excludeName =
                    "org.springframework.ai.model.google.genai.autoconfigure.chat.GoogleGenAiChatAutoConfiguration")
    @Import({ChatCoreIdentitySecurity.class, ChatCoreIdentityController.class, SecurityConfig.class, JwtFilter.class,
            JWTService.class, MyUserDetailsService.class, ApiLoggingFilter.class})
    static class TestApplication {
        @Bean
        UserRepository userRepository() {
            return mock(UserRepository.class);
        }
    }
}
