package jp.co.translacat.infrastructure.client.legacy;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Duration;

@Slf4j
@Service
public class GoogleProxy {
    private final WebClient googleProxyWebClient;

    @Value("${external.google.proxy-url}") private String googleProxyUrl;

    public GoogleProxy(@Qualifier("googleProxyWebClient") WebClient webClient) {
        this.googleProxyWebClient = webClient;
    }

    public <T> T get(String uri, Class<T> responseType) {
        return doRequest(uri, responseType);
    }

    // 대상 URI를 프록시의 url 쿼리로 전달하고 지정 응답 타입으로 읽는다. 빈 응답·너무 짧은 문자열은 기존 재시도 후 실패를 전달한다.
    private <T> T doRequest(String uri, Class<T> responseType) {
        // 프록시 기준 URI에 대상 주소를 값으로 추가한 뒤 그 주소로만 요청한다.
        String finalUri =
                UriComponentsBuilder.fromUri(URI.create(googleProxyUrl)).queryParam("url", uri).build().toUriString();

        log.info("[GoogleProxy] Final Proxy URL: {}", finalUri);

        return googleProxyWebClient.get()
                .uri(finalUri)
                .exchangeToMono(response -> {
                    log.info("[GoogleProxy] Status Code: {}", response.statusCode());
                    // 헤더 정보 출력 (디버깅용)
                    response.headers().asHttpHeaders().forEach((k, v) -> log.debug("Header: {} = {}", k, v));
                    return response.bodyToMono(responseType);
                })
                //                .retrieve()
                //                .onStatus(
                //                        status -> !status.is2xxSuccessful(),
                //                        resp -> Mono.error(new RuntimeException("HTTP " + resp.statusCode()))
                //                )
                //                .bodyToMono(responseType)
                // 디코딩 후 비어 있거나 문자열 길이 기준을 못 맞춘 응답도 재시도 대상으로 보낸다.
                .switchIfEmpty(Mono.error(new RuntimeException("empty body")))
                .flatMap(r -> {
                    if (r instanceof String s && s.length() < 500) {
                        return Mono.error(new RuntimeException("small body"));
                    }
                    return Mono.just(r);
                })
                .retryWhen(reactor.util.retry.Retry.fixedDelay(5, Duration.ofSeconds(2)))
                .onErrorMap(e -> {
                    String cause = e.getCause() != null ? e.getCause().getMessage() : e.getMessage();
                    return new RuntimeException(
                            "GoogleProxy failed after retry. url=" + finalUri + ", cause=" + cause, e);
                })
                .block();
    }
}
