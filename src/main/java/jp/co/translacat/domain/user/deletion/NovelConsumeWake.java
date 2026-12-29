package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

/** 이미 영속된 동일 소비 결속을 Go 관리 서비스의 전용 mTLS 수신 포트에 한 번 전달한다. */
final class NovelConsumeWake implements NovelCoreConsume.Wake {
    private static final Duration CONNECT = Duration.ofSeconds(2);
    private final ObjectMapper json = new ObjectMapper();
    private final URI target;
    private final HttpClient http;

    /** wake 전용 클라이언트 인증서와 Go 서버 신뢰를 별도 SSL 번들로 받는다. */
    NovelConsumeWake(int port, SSLContext tls) {
        if (port < 1024 || port > 65535) {
            throw new IllegalArgumentException("Invalid Go wake port");
        }
        target = URI.create("https://127.0.0.1:" + port + "/internal/v2/novel/core/wake");
        http = HttpClient.newBuilder().sslContext(tls).connectTimeout(CONNECT)
                .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** 204는 Go가 완료 회수까지 끝낸 응답이다. 시간 초과나 실패는 예약을 보존하며 재발송하지 않는다. */
    @Override
    public void begin(NovelConsumeWire.Binding binding, Instant deadline) {
        var remaining = Duration.between(Instant.now(), deadline);
        if (remaining.isZero() || remaining.isNegative()) {
            return;
        }
        try {
            byte[] body = json.writeValueAsBytes(new Offer(binding.intent(), binding.scope(), binding.acceptance(),
                    binding.lease(), binding.epoch(), binding.request(), binding.registry(), binding.manifest(),
                    binding.evidence(), deadline.toEpochMilli()));
            var request = HttpRequest.newBuilder(target).timeout(remaining)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            var pending = http.sendAsync(request, ignored -> new AccountDeletionRemoteClients.BoundedBody());
            try {
                var response = pending.get(Math.max(1, remaining.toMillis()), TimeUnit.MILLISECONDS);
                if (response.statusCode() != 204 || response.body().length != 0) {
                    return;
                }
            } finally {
                pending.cancel(true);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception unavailable) {
            // 반대편 의도 또는 응답이 불확실하면 원래 작업은 상태 조회로만 대조한다.
        }
    }

    @JsonPropertyOrder({"intent", "scope", "acceptance", "lease", "epoch", "request", "registry", "manifest",
            "evidence", "until"})
    private record Offer(String intent, String scope, String acceptance, long lease, long epoch, String request,
                         String registry, String manifest, String evidence, long until) {}
}
