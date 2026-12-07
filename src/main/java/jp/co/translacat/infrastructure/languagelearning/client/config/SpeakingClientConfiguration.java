package jp.co.translacat.infrastructure.languagelearning.client.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningSpeakingClient;
import jp.co.translacat.infrastructure.languagelearning.client.security.LanguageLearningInternalJwtProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;

@Configuration
public class SpeakingClientConfiguration {
    /**
     * LL의 음성 인식과 음성 합성까지 기다릴 수 있는 말하기 전용 HTTP 클라이언트를 구성한다.
     * 원점 또는 말하기 전용 기한이 올바르지 않으면 초기화에 실패한다.
     */
    @Bean
    public LanguageLearningSpeakingClient languageLearningSpeakingClient(RestClient.Builder builder,
            LanguageLearningClientProperties properties, LanguageLearningInternalJwtProvider jwt, ObjectMapper json) {
        // 음성 발화는 LL이 STT·대화·TTS를 마친 뒤 응답하므로 일반 조회의 5초 기한을 공유하지 않는다.
        LanguageLearningClientConfiguration.validate(properties);
        int timeout = properties.getSpeaking().getReadTimeoutMs();
        if (timeout < 1000 || timeout > 600000) {
            throw new IllegalStateException("Speaking HTTP timeout은 1000~600000ms여야 합니다.");
        }

        var http = HttpClient.newBuilder()
                           .connectTimeout(Duration.ofMillis(properties.getRemote().getConnectTimeoutMs()))
                           .followRedirects(HttpClient.Redirect.NEVER)
                           .version(HttpClient.Version.HTTP_1_1)
                           .build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMillis(timeout));

        // 말하기 읽기 기한이 다른 클라이언트에 전파되지 않도록 전용 팩토리를 복제된 빌더에 등록한다.
        var client = builder.clone().baseUrl(properties.getUrl().replaceAll("/+$", "")).requestFactory(factory).build();
        return new LanguageLearningSpeakingClient(client, jwt, json);
    }
}
