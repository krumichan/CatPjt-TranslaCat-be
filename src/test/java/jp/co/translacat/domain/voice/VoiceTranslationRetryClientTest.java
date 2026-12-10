package jp.co.translacat.domain.voice;

import jp.co.translacat.domain.voice.model.VoiceTranslationRetryContext;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.infrastructure.client.ai.server.voice.VoiceAiTranslationRetryClient;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.*;

class VoiceTranslationRetryClientTest {
    private final VoiceTranslationRetryContext context =
            new VoiceTranslationRetryContext("Synthetic sentence.", "en", "ko");

    // 애플리케이션의 재시도 제한을 적용한 빈이 5.3초 뒤에 오는 모의 AI 응답을 성공으로 반환하는지 검증한다.
    @Test
    void configuredClientAcceptsTranslationResponseAfterTheOldFiveSecondLimit() throws Exception {
        // 준비: 실제 application.properties의 retry 시간 설정을 사용하고 5초보다 늦은 AI 응답을 구성한다.
        var properties = new Properties();
        try (var input = getClass().getResourceAsStream("/application.properties")) {
            properties.load(input);
        }

        // 설정 원본을 읽은 뒤 테스트 컨테이너에 값과 모의 교환 함수를 넣고 실제 Bean의 제한을 적용한다.
        try (var beans = new AnnotationConfigApplicationContext()) {
            beans.getEnvironment().getPropertySources().addFirst(new MapPropertySource("retry-test",
                    Map.of("ai-server.url", "http://localhost:1", "ai-server.api-key", "synthetic-key",
                            "translacat.voice.ai-retry-timeout-ms",
                            properties.getProperty("translacat.voice.ai-retry-timeout-ms"))));
            beans.registerBean(
                    WebClient.class,
                    () -> WebClient.builder()
                            .exchangeFunction(request -> Mono.delay(Duration.ofMillis(5300))
                                    .map(ignored -> response(
                                            HttpStatus.OK,
                                            "{\"translatedText\":\"합성 문장입니다.\",\"translationSkipped\":false}")))
                            .build());
            beans.register(VoiceAiTranslationRetryClient.class);
            beans.refresh();

            // 실행
            var result = beans.getBean(VoiceAiTranslationRetryClient.class).retry("synthetic", 1L, context);

            // 검증: AI의 정상 처리 시간 안에 받은 응답을 BE가 먼저 취소하지 않는다.
            assertThat(result.translatedText()).isEqualTo("합성 문장입니다.");
        }
    }

    // AI 504의 정해진 번역 타임아웃 코드를 공개 BusinessException으로 매핑하고 내부 메시지를 숨기는지 검증한다.
    @Test
    void aiTimeoutResponsePreservesItsPublicErrorCode() {
        // 준비
        var client = client(request
                -> Mono.just(response(HttpStatus.GATEWAY_TIMEOUT,
                        "{\"detail\":{\"code\":\"VOICE_AI_TRANSLATION_TIMEOUT\",\"message\":\"provider internals\"}}")));

        // 실행/검증: AI의 구체적 오류 코드는 유지하고 외부 상세 메시지는 전달하지 않는다.
        assertThatThrownBy(() -> client.retry("synthetic", 1L, context))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo(VoiceErrorCode.AI_TRANSLATION_TIMEOUT);
                    assertThat(error.getMessage()).doesNotContain("provider internals");
                });
    }

    // 응답이 없는 모의 교환에서 로컬 대기 한도를 넘으면 같은 공개 번역 타임아웃 코드를 반환하는지 검증한다.
    @Test
    void localResponseDeadlineIsAlsoReportedAsTranslationTimeout() {
        // 준비: 응답이 없는 AI 호출을 짧은 시험 전용 deadline으로 취소한다.
        var client = client(request -> Mono.never());
        ReflectionTestUtils.setField(client, "retryTimeoutMs", 10L);

        // 실행/검증
        assertThatThrownBy(() -> client.retry("synthetic", 1L, context))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(VoiceErrorCode.AI_TRANSLATION_TIMEOUT));
    }

    // 해석할 수 없는 502 응답의 오류 코드가 일반 재시도 실패로 매핑되는지 검증한다.
    @Test
    void unrecognizedErrorBodyKeepsGenericRetryFailure() {
        // 준비
        var client = client(request
                -> Mono.just(
                        response(HttpStatus.BAD_GATEWAY, "{\"detail\":{\"code\":\"unrecognized upstream detail\"}}")));

        // 실행/검증
        assertThatThrownBy(() -> client.retry("synthetic", 1L, context))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(VoiceErrorCode.TRANSLATION_RETRY_FAILED));
    }

    // 지정한 모의 HTTP 교환을 사용하고 기본 응답 제한을 8초로 맞춘 시험 클라이언트를 반환한다.
    private VoiceAiTranslationRetryClient client(ExchangeFunction exchange) {
        var client = new VoiceAiTranslationRetryClient(WebClient.builder().exchangeFunction(exchange).build());
        ReflectionTestUtils.setField(client, "aiServerUrl", "http://localhost:1");
        ReflectionTestUtils.setField(client, "aiServerApiKey", "synthetic-key");
        ReflectionTestUtils.setField(client, "retryTimeoutMs", 8000L);
        return client;
    }

    // 주어진 상태와 본문을 JSON Content-Type을 가진 모의 응답으로 감싼다.
    private static ClientResponse response(HttpStatus status, String body) {
        return ClientResponse.create(status)
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .body(body)
                .build();
    }
}
