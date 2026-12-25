package jp.co.translacat.domain.listening;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import java.net.http.HttpClient;
import java.time.Duration;

/** Core가 검증한 계정으로만 듣기 내부 API를 호출한다. */
@Component
@ConditionalOnExpression("${listening.enabled:false} or ${listening.cleanup-enabled:false}")
class ListeningClient {
    private final RestClient client;
    private final java.net.URI health;

    /** 전용 연결에만 인증을 적용하고 리다이렉트를 허용하지 않는다. */
    ListeningClient(
            @Value("${listening.url}") String url,
            @Value("${listening.core-token}") String token) {
        if (token.length() < 32) {
            throw new IllegalArgumentException("Invalid listening credential");
        }

        // 내부 통신 지연이 기존 Core 요청을 오래 점유하지 않도록 제한한다.
        var http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(6));
        health = java.net.URI.create(url + "/healthz");
        client = RestClient.builder()
                .baseUrl(url + "/internal/v1/listening")
                .requestFactory(factory)
                .defaultHeaders(headers -> headers.setBearerAuth(token))
                .build();
    }

    /** 탈퇴 처리에 필요한 서비스가 기동됐는지 확인한다. */
    void requireReady() {
        var response = client.get().uri(health).retrieve().toBodilessEntity();
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("Listening service unavailable");
        }
    }

    /** 고정된 경로로 전송하며 내부 인증 오류나 저장소의 세부 사유를 외부에 전달하지 않는다. */
    JsonNode send(long owner, HttpMethod method, String path, ListeningController.Mark mark) {
        try {
            // 공개 요청 헤더와 사용자 토큰을 복사하지 않는다.
            var request = client.method(method).uri(path)
                    .header("X-Listening-Owner", Long.toString(owner));
            if (mark != null) {
                request.contentType(MediaType.APPLICATION_JSON).body(mark);
            }

            // 빈 응답을 성공으로 표시하지 않는다.
            var result = request.retrieve().body(JsonNode.class);
            if (result != null && !result.isNull()) {
                return result;
            }
        } catch (RestClientResponseException failure) {
            if (failure.getStatusCode().value() == 400) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
        } catch (RestClientException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
