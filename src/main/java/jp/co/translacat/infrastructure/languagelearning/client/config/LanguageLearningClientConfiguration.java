package jp.co.translacat.infrastructure.languagelearning.client.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningKeywordClient;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningLevelTestClient;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningSettingsClient;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningWritingClient;
import jp.co.translacat.infrastructure.languagelearning.client.security.LanguageLearningInternalJwtProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;

@Configuration
@EnableConfigurationProperties(LanguageLearningClientProperties.class)
public class LanguageLearningClientConfiguration {
    // 원점과 양수 HTTP 기한을 검사한다. 잘못된 설정은 클라이언트 빈을 만들기 전에 예외로 알린다.
    static void validate(LanguageLearningClientProperties properties) {
        requireText(properties.getUrl(), "language-learning.url");
        URI uri;
        try {
            uri = URI.create(properties.getUrl());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Language Learning URL 형식이 올바르지 않습니다.");
        }

        // URI 파싱 후 서비스 접두어를 안전하게 붙일 수 있는 원점인지 확인한다. 평문은 로컬 연결에서만 허용한다.
        if ((!"http".equals(uri.getScheme()) && !"https".equals(uri.getScheme()))
                || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))) {
            throw new IllegalStateException(
                    "Language Learning URL은 자격증명/쿼리/경로가 없는 http(s) 원점이어야 합니다.");
        }
        if ("http".equals(uri.getScheme())
                && !java.util.Set.of("localhost", "127.0.0.1", "[::1]", "::1").contains(uri.getHost())) {
            throw new IllegalStateException("loopback 이외의 Language Learning URL에는 HTTPS가 필요합니다.");
        }

        // 원점 검증을 마치고 HTTP 팩토리에 들어갈 연결·읽기 기한을 확인한다.
        LanguageLearningClientProperties.Remote remote = properties.getRemote();
        if (remote.getConnectTimeoutMs() <= 0 || remote.getReadTimeoutMs() <= 0) {
            throw new IllegalStateException("Language Learning HTTP timeout은 0보다 커야 합니다.");
        }
    }

    // 고정 경로를 붙이기 위해 원점 끝의 슬래시를 모두 제거한 문자열을 반환한다.
    private static String trimTrailingSlash(String value) {
        String result = value;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " 설정이 필요합니다.");
        }
    }

    @Bean

    public LanguageLearningInternalJwtProvider languageLearningInternalJwtProvider(
            LanguageLearningClientProperties properties) {
        return new LanguageLearningInternalJwtProvider(properties, Clock.systemUTC());
    }

    /**
     * 유효한 LL 설정으로 공용 HTTP 클라이언트를 구성한다.
     * 연결·읽기 기한을 분리하고 고정된 원점에 직접 요청하는 빈을 반환한다.
     */
    @Bean("languageLearningRestClient")
    public RestClient languageLearningRestClient(
            RestClient.Builder builder, LanguageLearningClientProperties properties) {
        validate(properties);

        // 설정을 검증한 다음 접속 기한을 적용한다. 리다이렉트 자동 추적을 끄고 내부 호출을 같은 원점에 묶는다.
        HttpClient httpClient = HttpClient.newBuilder()
                                        .connectTimeout(Duration.ofMillis(properties.getRemote().getConnectTimeoutMs()))
                                        .followRedirects(HttpClient.Redirect.NEVER)
                                        .version(HttpClient.Version.HTTP_1_1)
                                        .build();

        // 연결을 담당하는 클라이언트가 준비된 뒤 팩토리에 별도 응답 대기 기한을 설정한다.
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(properties.getRemote().getReadTimeoutMs()));

        return builder.baseUrl(trimTrailingSlash(properties.getUrl()))
                .requestFactory(requestFactory)
                .defaultHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    @Bean

    public LanguageLearningSettingsClient languageLearningSettingsClient(
            @Qualifier("languageLearningRestClient") RestClient languageLearningRestClient,
            LanguageLearningInternalJwtProvider jwtProvider, ObjectMapper objectMapper) {
        return new LanguageLearningSettingsClient(languageLearningRestClient, jwtProvider, objectMapper);
    }

    @Bean

    public LanguageLearningKeywordClient languageLearningKeywordClient(
            @Qualifier("languageLearningRestClient") RestClient restClient,
            LanguageLearningInternalJwtProvider jwtProvider, ObjectMapper objectMapper) {
        return new LanguageLearningKeywordClient(restClient, jwtProvider, objectMapper);
    }

    /**
     * 레벨 테스트 전용 응답 기한과 사용자 JWT·응답 매퍼를 사용하는 빈을 반환한다.
     * 검증에 실패한 원점이나 전용 기한으로는 빈을 시작하지 않는다.
     */
    @Bean
    public LanguageLearningLevelTestClient languageLearningLevelTestClient(RestClient.Builder builder,
            LanguageLearningClientProperties properties, LanguageLearningInternalJwtProvider jwtProvider,
            ObjectMapper mapper) {
        validate(properties);
        int timeout = properties.getLevelTest().getReadTimeoutMs();
        if (timeout < 1000 || timeout > 600000)
            throw new IllegalStateException("레벨 테스트 HTTP timeout은 1000~600000ms여야 합니다.");
        var http = HttpClient.newBuilder()
                           .connectTimeout(Duration.ofMillis(properties.getRemote().getConnectTimeoutMs()))
                           .followRedirects(HttpClient.Redirect.NEVER)
                           .build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMillis(timeout));

        // 전용 기한을 설정한 팩토리는 복제한 빌더에만 등록해 공용 조회 클라이언트 설정에 영향을 주지 않게 한다.
        var client = builder.clone().baseUrl(trimTrailingSlash(properties.getUrl())).requestFactory(factory).build();
        return new LanguageLearningLevelTestClient(client, jwtProvider, mapper);
    }

    /**
     * LL의 작문 평가 작업 기한을 포함하는 전용 HTTP 클라이언트를 반환한다.
     * 잘못된 원점 또는 작문 작업을 기다릴 수 없는 기한은 빈 초기화 오류가 된다.
     */
    @Bean
    public LanguageLearningWritingClient languageLearningWritingClient(RestClient.Builder builder,
            LanguageLearningClientProperties properties, LanguageLearningInternalJwtProvider jwtProvider,
            ObjectMapper mapper) {
        validate(properties);
        int timeout = properties.getWriting().getReadTimeoutMs();
        if (timeout < 240000 || timeout > 600000)
            throw new IllegalStateException("Writing HTTP timeout은 LL의 240초 작업 기한을 포함해야 합니다.");
        var http = HttpClient.newBuilder()
                           .connectTimeout(Duration.ofMillis(properties.getRemote().getConnectTimeoutMs()))
                           .followRedirects(HttpClient.Redirect.NEVER)
                           .build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMillis(timeout));

        // 작문 전용 읽기 기한과 리다이렉트 제한을 완성한 다음 공용 빌더를 복제해 전용 연결을 등록한다.
        var client = builder.clone().baseUrl(trimTrailingSlash(properties.getUrl())).requestFactory(factory).build();
        return new LanguageLearningWritingClient(client, jwtProvider, mapper);
    }
}
