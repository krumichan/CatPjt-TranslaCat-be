package jp.co.translacat.global.config;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 비동기 서블릿이 초기 요청 스레드를 반납하고도 소진 대상에 남는지 실제 컨테이너로 확인한다. */
class AsyncDrainTest {
    // 애플리케이션과 같은 내장 Tomcat의 루프백에서만 실행한다.
    @Test
    void waitsForAsyncCompletion(@TempDir Path directory) throws Exception {
        // 준비
        var activity = new RuntimeActivity(directory.resolve("owner"), "green_01");
        var reporter = new DrainReporting(activity, null, null, null);
        var pending = new CompletableFuture<AsyncContext>();
        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(InetAddress.getByName("127.0.0.1"));
        var server = factory.getWebServer(context -> {
            reporter.drainRequests().onStartup(context);
            var registration = context.addServlet("hold", new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) {
                    pending.complete(request.startAsync());
                }
            });
            registration.setAsyncSupported(true);
            registration.addMapping("/hold");
        });
        server.start();

        // 실행. 비동기 작업이 완료되기 전에는 요청이 계속 집계된다.
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort() + "/hold"))
                    .timeout(Duration.ofSeconds(10)).GET().build();
            var response = client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
            var context = pending.get(5, TimeUnit.SECONDS);
            try {
                await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2))
                        .until(() -> activity.counts().activeRequests() == 1);
            } finally {
                context.complete();
            }

            // 검증
            assertThat(response.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            await().atMost(Duration.ofSeconds(2)).until(() -> activity.counts().activeRequests() == 0);
            assertThat(activity.counts().requests()).isOne();
        } finally {
            server.stop();
            server.destroy();
            reporter.close();
        }
    }
}
