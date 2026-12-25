package jp.co.translacat.infrastructure.chat.core.directory;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.persistence.EntityManagerFactory;
import jp.co.translacat.domain.user.block.service.UserBlockService;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.friend.request.entity.FriendRequest;
import jp.co.translacat.domain.user.friend.request.repository.FriendRequestRepository;
import jp.co.translacat.domain.user.friend.service.FriendService;
import jp.co.translacat.domain.user.profile.entity.UserProfile;
import jp.co.translacat.domain.user.profile.repository.UserProfileRepository;
import jp.co.translacat.domain.user.profile.storage.model.ImageStorageUpload;
import jp.co.translacat.domain.user.profile.storage.port.ImageStoragePort;
import jp.co.translacat.domain.user.profile.storage.service.ProfileImageValidator;
import jp.co.translacat.domain.user.profile.storage.service.UserProfileImageUrlResolver;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.infrastructure.chat.core.ChatCoreIdentitySecurity;
import jp.co.translacat.infrastructure.chat.core.storage.ChatCoreStorageController;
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
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class ChatCoreDirectoryStorageHttpTest {
    public static final long ID = 9007199254740993L;
    private static final byte[] KEY = new byte[64];
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    private static ServletWebServerApplicationContext context;
    private static URI origin;
    private UserRepository users;
    private UserProfileRepository profiles;
    private MemoryStorage storage;
    private static final String OBJECT = "open-chat-profiles/73/00000000-0000-0000-0000-000000000001.png";
    private static final byte[] PNG = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};

    // 서명용 임시 키와 루프백 포트를 확정해 실제 HTTP 검증에서 같은 서버를 사용한다.
    @BeforeAll
    static void start() {
        new SecureRandom().nextBytes(KEY);
        context = createServer(KEY);
        origin = URI.create("http://127.0.0.1:" + context.getWebServer().getPort());
    }

    @AfterAll
    static void stop() {
        if (context != null)
            context.close();
    }

    /**
     * 계정·관계·파일 저장소 대역으로 격리된 Core 서버를 시작한다.
     * @param key 이번 실행의 서비스 토큰을 검증할 합성 키
     * @return 루프백에 바인딩된 컨텍스트. 호출자가 종료한다.
     */
    public static ServletWebServerApplicationContext createServer(byte[] key) {
        // default properties보다 host 환경변수 우선순위가 높으므로 합성 설정은 process 내부 인자로 고정한다.
        // OS 명령줄에는 test main만 있고, 이 메모리 인자의 임시 key를 출력하지 않는다.
        var settings = new LinkedHashMap<String, Object>();
        settings.put("server.address", "127.0.0.1");
        settings.put("server.port", "0");
        settings.put("spring.main.banner-mode", "off");
        settings.put("logging.level.root", "OFF");
        settings.put("spring.config.location", "optional:classpath:/chat-core-directory-isolated-test.properties");
        settings.put("spring.config.additional-location",
                "optional:classpath:/chat-core-directory-isolated-test.properties");
        settings.put("spring.config.import", "optional:classpath:/chat-core-directory-isolated-test.properties");
        settings.put("spring.profiles.active", "chat-contract-test");
        settings.put("chat.core.identity.enabled", "true");
        settings.put("chat.core.identity.environment", "Development");
        settings.put("chat.core.identity.issuer", "translacat-chat");
        settings.put("chat.core.identity.audience", "translacat-be");
        settings.put("chat.core.identity.service", "translacat-chat");
        settings.put("chat.core.identity.secret-base64", Base64.getEncoder().encodeToString(key));

        // 모든 설정을 완성한 뒤 명시적 실행 인자로 변환해 호스트 설정의 영향을 차단한다.
        String[] arguments = settings.entrySet()
                                     .stream()
                                     .map(setting -> "--" + setting.getKey() + "=" + setting.getValue())
                                     .toArray(String[] ::new);
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(TestApplication.class).run(arguments);
    }

    // 케이스마다 저장소 호출 이력과 메모리 객체를 비운 다음 공통 계정 상태를 다시 준비한다.
    @BeforeEach
    void prepare() {
        users = context.getBean(UserRepository.class);
        profiles = context.getBean(UserProfileRepository.class);
        storage = context.getBean(MemoryStorage.class);

        // 사용할 대역을 꺼낸 다음 이전 케이스의 응답과 개체를 정리한다.
        reset(users, profiles, context.getBean(FriendService.class), context.getBean(UserBlockService.class),
                context.getBean(FriendRequestRepository.class));
        storage.values.clear();

        // 정리가 끝난 뒤 기본 응답을 등록해야 이번 요청에서 발생한 호출을 구별할 수 있다.
        seed(context);
    }

    /**
     * 대역 저장소에 큰 정수 ID를 가진 요청자와 관계 조회 대상 하나를 등록한다.
     * @param server 공통 계정·프로필 대역을 포함한 격리 테스트 컨텍스트
     */
    public static void seed(ServletWebServerApplicationContext server) {
        var users = server.getBean(UserRepository.class);
        User user = User.createLocalUser(
                "synthetic@example.invalid", "never-expose-password", "username", Role.ADMIN, "public-large");
        user.setId(ID);
        when(users.findById(ID)).thenReturn(Optional.of(user));
        when(users.findByPublicId("public-large")).thenReturn(Optional.of(user));
        when(users.existsById(ID)).thenReturn(true);

        // 요청자를 준비한 다음 별도 대상을 등록해 자기 자신과 상대 계정의 조회를 구분한다.
        User target = User.createLocalUser("target@example.invalid", "unused", "target", Role.USER, "public-target");
        target.setId(74L);
        when(users.findById(74L)).thenReturn(Optional.of(target));
        when(users.existsById(74L)).thenReturn(true);
        when(users.findAllById(any())).thenReturn(List.of(target, user));
        when(server.getBean(UserProfileRepository.class).findByUserIdInAndDeletedFalse(any())).thenReturn(List.of());
    }

    /** 여러 내부 ID를 한 SQL 호출로 읽고 요청 순서·누락 순서를 HTTP 응답에 유지한다. */
    @Test
    void accountLookupBatchesUserIdsAndKeepsRequestedOrder() throws Exception {
        // 준비: 저장소는 역순으로 반환하지만 요청은 큰 ID가 먼저다.
        clearInvocations(users, profiles);

        // 실행
        var response = json("/accounts/lookup", "chat:accounts:read",
                "{\"userIds\":[" + ID + ",74,99," + ID + "],\"publicIds\":[]}");

        // 검증: 중복 ID는 한 번만 투영하고 누락은 별도 배열로 돌려준다.
        assertThat(response.statusCode()).isEqualTo(200);
        var body = JSON.readTree(response.body());
        assertThat(body.path("accounts").size()).isEqualTo(2);
        assertThat(body.at("/accounts/0/userId").longValue()).isEqualTo(ID);
        assertThat(body.at("/accounts/1/userId").longValue()).isEqualTo(74L);
        assertThat(body.at("/missingUserIds/0").longValue()).isEqualTo(99L);
        verify(users, times(1)).findAllById(any());
        verify(users, never()).findById(any());
        verify(profiles, times(1)).findByUserIdInAndDeletedFalse(any());
    }

    // 큰 ID의 정밀도와 비어 있는 실제 프로필, 누락 목록이 HTTP 계약대로 유지되는지 확인한다.
    @Test
    void accountProjectionPreservesLongIdDefaultSummaryAndNullableActualProfile() throws Exception {
        // 실행
        var response = json("/accounts/lookup", "chat:accounts:read", "{\"userIds\":[" + ID + ",99],\"publicIds\":[]}");

        // 응답의 ID와 두 프로필 표현을 확인한 다음 저장 호출이 발생하지 않았는지 검증한다.
        assertThat(response.statusCode()).isEqualTo(200);
        var body = JSON.readTree(response.body());
        var account = body.path("accounts").get(0);
        assertThat(account.path("userId").longValue()).isEqualTo(ID);
        assertThat(account.path("profile").isNull()).isTrue();
        assertThat(account.path("summary").path("nickname").textValue()).isEqualTo("username");
        assertThat(body.path("missingUserIds").get(0).longValue()).isEqualTo(99);
        assertThat(response.body()).doesNotContain("password", "authority", "ROLE_ADMIN", "socialId");
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        verify(profiles, never()).save(any());
        verify(users, never()).save(any());
    }

    // 공개 ID로 찾은 계정이 현재 프로필과 저장소 URL을 제공하고 누락된 공개 ID는 별도 배열에 담는지 확인한다.
    @Test
    void actualProfileAndPublicIdLookupUseCurrentStorageUrlProjection() throws Exception {
        // 프로필 이미지 키가 있는 계정을 준비해 저장소의 URL 변환까지 확인한다.
        var profile = UserProfile.createDefault(users.findById(ID).orElseThrow());
        profile.updateText("별명", "상태");
        profile.replaceProfileImageObjectKey("user-profiles/73/legacy.png");
        when(profiles.findByUserIdInAndDeletedFalse(any())).thenReturn(List.of(profile));

        // 실행
        var response = json("/accounts/lookup", "chat:accounts:read",
                "{\"userIds\":[],\"publicIds\":[\"public-large\",\"absent\"]}");

        // 검증
        var body = JSON.readTree(response.body());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(body.at("/accounts/0/profile/nickname").textValue()).isEqualTo("별명");
        assertThat(body.at("/accounts/0/profile/profileImageUrl").textValue())
                .isEqualTo("https://synthetic.invalid/user-profiles/73/legacy.png");
        assertThat(body.at("/missingPublicIds/0").textValue()).isEqualTo("absent");
    }

    // 계정 조회 본문을 입력 경계에서 거부할 때 두 저장소 모두 조회하지 않는지 확인한다.
    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"userIds\":[0],\"publicIds\":[]}", "{\"userIds\":[\"73\"],\"publicIds\":[]}",
                         "{\"userIds\":[9223372036854775808],\"publicIds\":[]}", "{\"userIds\":[],\"publicIds\":[]}",
                         "{\"userIds\":[73],\"userIds\":[74],\"publicIds\":[]}",
                         "{\"userIds\":[73],\"publicIds\":[],\"role\":\"ADMIN\"}"})
    void invalidAccountBodyNeverTouchesCore(String body) throws Exception {
        // 준비
        clearInvocations(users, profiles);

        // 서비스 인증은 정상인 채로 유효하지 않은 본문만 전달한다.
        var response = json("/accounts/lookup", "chat:accounts:read", body);
        // 검증
        assertThat(response.statusCode()).isEqualTo(400);
        verifyNoInteractions(users, profiles);
    }

    // 기존 관계 상태의 우선순위가 HTTP 응답에서도 유지되고 누락 계정은 따로 반환되는지 확인한다.
    @ParameterizedTest
    @ValueSource(strings = {"SELF", "BLOCKED", "FRIEND", "REQUEST_SENT", "REQUEST_RECEIVED", "NONE"})
    void relationshipUsesExistingPriorityPolicy(String expected) throws Exception {
        // 자기 자신, 친구, 차단, 요청 방향을 각 경우에 맞춰 준비한다.
        long target = expected.equals("SELF") ? ID : 74;
        when(context.getBean(UserBlockService.class).isBlockedBetween(ID, target))
                .thenReturn(expected.equals("BLOCKED"));
        when(context.getBean(FriendService.class).areFriends(ID, target))
                .thenReturn(expected.equals("FRIEND") || expected.equals("BLOCKED"));
        if (expected.startsWith("REQUEST_")) {
            User source = users.findById(ID).orElseThrow();
            User other = users.findById(74L).orElseThrow();
            when(context.getBean(FriendRequestRepository.class).findBetweenUsersByStatus(any(), any(), any()))
                    .thenReturn(Optional.of(expected.equals("REQUEST_SENT") ? FriendRequest.create(source, other)
                                                                            : FriendRequest.create(other, source)));
        }

        // 관계가 있는 계정과 찾을 수 없는 계정을 같은 요청에 넣어 두 결과를 함께 검사한다.
        var response = json("/relations/query", "chat:relations:read",
                "{\"requesterUserId\":" + ID + ",\"targetUserIds\":[" + target + ",99]}");
        // 검증
        assertThat(response.statusCode()).isEqualTo(200);
        var body = JSON.readTree(response.body());
        assertThat(body.at("/relations/0/friendStatus").textValue()).isEqualTo(expected);
        assertThat(body.at("/missingUserIds/0").longValue()).isEqualTo(99);
    }

    // 다른 작업용 서비스 권한을 계정 조회에 사용하면 계정과 프로필을 읽기 전에 거부하는지 확인한다.
    @Test
    void exactOperationScopeAndServiceSubjectAreRequiredBeforeLookup() throws Exception {
        // 준비
        clearInvocations(users, profiles);

        // 조회 본문은 그대로 보내고 서비스 권한만 다른 작업용으로 교체한다.
        var response = json("/accounts/lookup", "chat:storage:read", "{\"userIds\":[73],\"publicIds\":[]}");
        // 검증
        assertThat(response.statusCode()).isEqualTo(401);
        verifyNoInteractions(users, profiles);
    }

    // 같은 합성 이미지 키를 저장·조회·삭제하며 각 HTTP 연산과 메모리 저장소의 최종 상태를 검사한다.
    @Test
    void rawImageStoreResolveAndDeleteUseOnlyTestMemoryStorage() throws Exception {
        // 실행: 실제 HTTP binary, JSON, 삭제 경로를 차례로 통과한다.
        var stored = request("PUT", "/storage/objects", "chat:storage:write", PNG, "image/png", OBJECT);
        var url = json(
                "/storage/urls", "chat:storage:read", JSON.writeValueAsString(Map.of("objectKeys", List.of(OBJECT))));
        var deleted = request("DELETE", "/storage/objects", "chat:storage:delete",
                JSON.writeValueAsBytes(Map.of("objectKey", OBJECT)), "application/json", null);

        // 앞선 저장과 URL 응답이 성공하고 마지막 삭제 이후 저장소에 객체가 남지 않는지 확인한다.
        assertThat(stored.statusCode()).isEqualTo(204);
        assertThat(url.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(url.body()).at("/objects/0/url").textValue()).endsWith(OBJECT);
        assertThat(deleted.statusCode()).isEqualTo(204);
        assertThat(storage.values).isEmpty();
    }

    // 허용되지 않는 저장소 키에 대해 URL 해석과 삭제가 모두 400으로 끝나는지 확인한다.
    @ParameterizedTest
    @ValueSource(strings = {"user-profiles/73/a.png", "open-chat-profiles/../a.png", "chat-ai/1/%2e%2e/a.png",
                         "chat-ai//a.png", "chat-ai/1/./a.png"})
    void storageCannotReadOrDeleteAnotherNamespaceOrTraversal(String key) throws Exception {
        // 실행
        var response =
                json("/storage/urls", "chat:storage:read", JSON.writeValueAsString(Map.of("objectKeys", List.of(key))));
        var deleted = request("DELETE", "/storage/objects", "chat:storage:delete",
                JSON.writeValueAsBytes(Map.of("objectKey", key)), "application/json", null);

        // 두 연산의 입력 오류와 대역 저장소의 최종 상태를 대조한다.
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(deleted.statusCode()).isEqualTo(400);
        assertThat(storage.values).isEmpty();
    }

    // 이미지 입력이나 키 규칙을 위반하면 객체 쓰기를 시작하지 않는지 확인한다.
    @ParameterizedTest
    @ValueSource(strings = {"signature", "mime", "size", "key"})
    void invalidUploadNeverWritesStorage(String failure) throws Exception {
        // 준비
        byte[] body = failure.equals("size")  ? new byte[10 * 1024 * 1024 + 1]
                : failure.equals("signature") ? new byte[] {1, 2, 3}
                                              : PNG;

        // 각 케이스에서 본문, 미디어 타입, 키 중 검증할 부분을 바꿔 저장 요청을 실행한다.
        var response = request("PUT", "/storage/objects", "chat:storage:write", body,
                failure.equals("mime") ? "image/jpeg" : "image/png",
                failure.equals("key") ? "chat-ai/1/arbitrary.png" : OBJECT);
        // 검증
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(storage.values).isEmpty();
    }

    private HttpResponse<String> json(String path, String scope, String body) throws Exception {
        return request(
                "POST", path, scope, body.getBytes(java.nio.charset.StandardCharsets.UTF_8), "application/json", null);
    }

    // 지정된 작업 권한으로 격리 서버에 실제 요청을 전송한다. 객체 키는 필요한 경로에만 넣는다.
    private HttpResponse<String> request(String method, String path, String scope, byte[] body, String type, String key)
            throws Exception {
        long now = Instant.now().getEpochSecond();
        var claims = Map.<String, Object>of("iss", "translacat-chat", "aud", "translacat-be", "sub", "translacat-chat",
                "service", "translacat-chat", "tokenUse", "chat-core-service", "environment", "Development", "scopes",
                List.of(scope), "iat", now, "exp", now + 120);
        String token = Jwts.builder().claims(claims).signWith(Keys.hmacShaKeyFor(KEY), Jwts.SIG.HS256).compact();

        // 서비스 자격을 발급한 뒤 요청의 바이트와 선택적 키 헤더를 전달한다.
        var request = HttpRequest.newBuilder(origin.resolve("/internal/v1/chat" + path))
                              .header("Content-Type", type)
                              .header("Authorization", "Bearer " + token)
                              .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        if (key != null)
            request.header("X-Chat-Object-Key", key);
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
                                     UserDetailsServiceAutoConfiguration.class},
            excludeName =
                    "org.springframework.ai.model.google.genai.autoconfigure.chat.GoogleGenAiChatAutoConfiguration")
    @Import({ChatCoreIdentitySecurity.class, ChatCoreDirectoryController.class, ChatCoreStorageController.class,
            UserProfileImageUrlResolver.class, ProfileImageValidator.class})
    static class TestApplication {
        @Bean
        EntityManagerFactory entityManagerFactory() {
            // 준비: mock 서비스의 @PersistenceContext도 처리되므로 DB 없는 슬라이스에 선언 의존성만 제공한다.
            return mock(EntityManagerFactory.class);
        }

        @Bean
        UserRepository users() {
            return mock(UserRepository.class);
        }

        @Bean
        UserProfileRepository profiles() {
            return mock(UserProfileRepository.class);
        }

        @Bean
        FriendService friends() {
            return mock(FriendService.class);
        }

        @Bean
        UserBlockService blocks() {
            return mock(UserBlockService.class);
        }

        @Bean
        FriendRequestRepository requests() {
            return mock(FriendRequestRepository.class);
        }

        @Bean
        MemoryStorage storage() {
            return new MemoryStorage();
        }
    }

    public static class MemoryStorage implements ImageStoragePort {
        final Map<String, byte[]> values = new ConcurrentHashMap<>();

        public void store(ImageStorageUpload upload) {
            values.put(upload.objectKey(), upload.bytes());
        }

        public void delete(String key) {
            values.remove(key);
        }

        public String resolvePublicUrl(String key) {
            return "https://synthetic.invalid/" + key;
        }
    }
}
