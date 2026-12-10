package jp.co.translacat.infrastructure.client.ai.server;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import jp.co.translacat.global.exception.AiServerFailureCode;
import jp.co.translacat.infrastructure.client.legacy.ExternalApiClient4xxException;
import org.junit.jupiter.api.Test;
import org.springframework.core.codec.DecodingException;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AiServerFailureClassifierTest {
    // 회로 차단, 연결 거절, 타임아웃과 원격 5xx가 각각 지정된 인프라 오류 코드로 분류되는지 확인한다.
    @Test
    void classifiesRetryableInfrastructureFailures() {
        assertThat(AiServerFailureClassifier.classify(mock(CallNotPermittedException.class)))
                .isEqualTo(AiServerFailureCode.CIRCUIT_OPEN);
        assertThat(AiServerFailureClassifier.classify(new ConnectException("refused")))
                .isEqualTo(AiServerFailureCode.CONNECT_FAILURE);
        assertThat(AiServerFailureClassifier.classify(new SocketTimeoutException("timed out")))
                .isEqualTo(AiServerFailureCode.CONNECT_TIMEOUT);
        assertThat(AiServerFailureClassifier.classify(response(503))).isEqualTo(AiServerFailureCode.HTTP_5XX);
    }

    // 원격 4xx, 응답 파싱 및 잘못된 인자 오류가 각각 최종 오류 유형으로 분류되는지 확인한다.
    @Test
    void classifiesTerminalProtocolAndConfigurationFailures() {
        assertThat(AiServerFailureClassifier.classify(new ExternalApiClient4xxException(response(422))))
                .isEqualTo(AiServerFailureCode.HTTP_4XX);
        assertThat(AiServerFailureClassifier.classify(new DecodingException("invalid json")))
                .isEqualTo(AiServerFailureCode.RESPONSE_DECODE);
        assertThat(AiServerFailureClassifier.classify(new IllegalArgumentException("bad URI")))
                .isEqualTo(AiServerFailureCode.CONFIGURATION);
    }

    private WebClientResponseException response(int status) {
        return WebClientResponseException.create(
                status, "downstream", HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
    }
}
