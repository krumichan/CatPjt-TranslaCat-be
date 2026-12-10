package jp.co.translacat.global.config;

import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * WebClientConfig 클래스
 * <p>
 * Spring WebFlux의 WebClient를 설정하는 구성 클래스입니다.
 * WebClient는 비동기/논블로킹 HTTP 요청을 보낼 때 사용됩니다.
 */
@Configuration
public class WebClientConfig {
    @Value("${web-client.timeout.response.seconds:60}") private Long responseTimeoutSeconds;

    @Value("${web-client.timeout.connect.milli:10000}") private Integer connectTimeoutMilli;

    /**
     * Reactor Netty의 연결·응답 제한과 기본 JSON 헤더를 쓰는 공용 HTTP 클라이언트를 등록한다.
     * 연결 제한은 기본 10초이며 응답 제한과 소켓 읽기·쓰기 제한은 설정된 응답 시간(기본 60초)을 사용한다.
     *
     * @param builder Spring이 제공하는 HTTP 클라이언트 빌더
     * @return 공용 연결 설정과 기본 Content-Type을 적용한 WebClient
     */
    @Bean
    public WebClient webClient(WebClient.Builder builder) {
        // Netty 채널이 연결된 시점에 읽기·쓰기 제한을 설정한다.
        HttpClient httpClient =
                HttpClient.create()
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMilli)
                        .responseTimeout(Duration.ofSeconds(responseTimeoutSeconds))
                        .doOnConnected(conn
                                -> conn.addHandlerLast(new ReadTimeoutHandler(responseTimeoutSeconds, TimeUnit.SECONDS))
                                        .addHandlerLast(
                                                new WriteTimeoutHandler(responseTimeoutSeconds, TimeUnit.SECONDS)));

        // 시간 제한을 적용한 전송 계층을 연결한 뒤 호출의 기본 헤더를 설정한다.
        return builder.clientConnector(new ReactorClientHttpConnector(httpClient))
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }
}
