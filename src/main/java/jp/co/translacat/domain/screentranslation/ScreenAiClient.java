package jp.co.translacat.domain.screentranslation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import jp.co.translacat.global.config.AiServiceConnection;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import jp.co.translacat.domain.screentranslation.ScreenAiDtos.TranslationRequest;
import jp.co.translacat.domain.screentranslation.ScreenAiDtos.TranslationResult;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

/** 화면의 선택 문구만 기존 AI 텍스트 엔드포인트로 보낸다. 카메라 서비스의 기동 여부와 독립적이다. */
@Component
@ConditionalOnProperty(prefix = "translacat.screen-ai", name = "enabled", havingValue = "true")
class ScreenAiClient {
    private final WebClient client;
    private final String baseUrl;
    private final String apiKey;

    /** AI 서버 호출에는 애플리케이션의 기본 WebClient 전송 설정을 사용한다. */
    @Autowired
    ScreenAiClient(@Qualifier("webClient") WebClient client, Environment environment) {
        this(client, AiServiceConnection.shared(environment));
    }

    // 관리자가 공용 AI 연결을 끈 경우 요청이나 사용량 예약을 시작하지 않는다.
    private ScreenAiClient(WebClient client, AiServiceConnection connection) {
        this(client, connection.url(), connection.key());
        if (!connection.enabled() || connection.url().isBlank() || connection.key().isBlank()) {
            throw new IllegalStateException("Screen AI requires an enabled AI connection");
        }
    }

    // AI 요청에 사용할 공통 접두사를 한 번 계산한다.
    ScreenAiClient(WebClient client, String aiUrl, String apiKey) {
        this.client = client;
        this.baseUrl = aiUrl.replaceFirst("/+$", "") + "/api/v1/camera-translation";
        this.apiKey = apiKey;
    }

    /** 표현 요청을 JSON으로 한 번 보내며 요청 기한을 적용한다. 전송 실패는 본문 대신 고정 실패 범주로 돌려준다. */
    TranslationResult translate(TranslationRequest request, Duration timeout) {
        if (apiKey.isBlank()) {
            throw new UpstreamFailure(FailureKind.UNAVAILABLE);
        }

        try {
            // 응답 매핑까지 완료해야 하는 전체 호출에 호출자의 남은 시간 한도를 적용한다.
            return client.post()
                    .uri(baseUrl + "/segments")
                    .header("X-API-KEY", apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(request)
                    .retrieve()
                    .bodyToMono(TranslationResult.class)
                    .timeout(timeout)
                    .block();
        } catch (RuntimeException failure) {
            throw new UpstreamFailure(failureKind(failure));
        }
    }

    // upstream HTTP 상태 또는 중첩된 타임아웃으로 실패 범주를 선택한다. upstream 오류 본문은 전달하지 않는다.
    private static FailureKind failureKind(RuntimeException failure) {
        if (failure instanceof WebClientResponseException response) {
            int code = response.getStatusCode().value();
            return switch (code) {
                case 400, 413, 415, 422 -> FailureKind.INVALID;
                case 504 -> FailureKind.TIMEOUT;
                default -> FailureKind.UNAVAILABLE;
            };
        }
        // HTTP 상태가 없으면 Reactor 등이 감싼 원인을 따라 클라이언트 시간 초과인지 확인한다.
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof TimeoutException || cause instanceof io.netty.handler.timeout.TimeoutException) {
                return FailureKind.TIMEOUT;
            }
        }
        return FailureKind.UNAVAILABLE;
    }

    enum FailureKind {
        INVALID, TIMEOUT, UNAVAILABLE
    }

    static final class UpstreamFailure extends RuntimeException {
        private final FailureKind kind;

        /** 민감한 전송 원인 대신 호출자가 처리할 실패 범주를 보존한다. */
        UpstreamFailure(FailureKind kind) {
            super(kind.name());
            this.kind = kind;
        }

        FailureKind kind() {
            return kind;
        }
    }
}
