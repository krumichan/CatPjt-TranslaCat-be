package catalog;

import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.novel.domain.NovelProblem;

import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** 내부 전용 클라이언트. 사용자 요청의 경로·헤더와 DB 연결은 전달하지 않는다. */
final class CatalogClient {
    private final CatalogWire wire;
    private final String scope;
    private final URI url;
    private final java.util.concurrent.atomic.AtomicLong calls = new java.util.concurrent.atomic.AtomicLong();

    // 요청 본문과 대상 정보 없이 전송 횟수만 제공한다.
    long count() {
        return calls.get();
    }

    // 키 하나씩 별도 구성하여 각 소비자에 필요한 권한만 주입한다.
    CatalogClient(int port, String scope, String key) {
        this.wire = new CatalogWire(key);
        this.scope = scope;
        url = URI.create("http://127.0.0.1:" + port + CatalogWire.PATH);
    }

    // 실패 시 자동 재전송·로컬 SQL 폴백을 하지 않는다.
    JsonNode call(Map<String, ?> body) {
        return send(body, Instant.now().getEpochSecond() + ":" + UUID.randomUUID());
    }

    // 요청·상태·본문을 모두 대조한 후에만 결과 또는 기존 업무 오류를 반환한다.
    JsonNode send(Map<String, ?> body, String stamp) {
        HttpURLConnection connection = null;
        try {
            byte[] data = CatalogWire.JSON.writeValueAsBytes(body);
            if (data.length > CatalogWire.LIMIT) {
                throw new IllegalArgumentException();
            }
            connection = (HttpURLConnection) url.toURL().openConnection(Proxy.NO_PROXY);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setConnectTimeout(1000);
            connection.setReadTimeout(9500);
            connection.setInstanceFollowRedirects(false);
            connection.setFixedLengthStreamingMode(data.length);
            connection.setRequestProperty("X-Stamp", stamp);
            connection.setRequestProperty("X-Scope", scope);
            connection.setRequestProperty("X-Signature", wire.sign("query", stamp, data));
            calls.incrementAndGet();
            try (var out = connection.getOutputStream()) {
                out.write(data);
            }

            int status = connection.getResponseCode();
            try (var in = status == 200 ? connection.getInputStream() : connection.getErrorStream()) {
                if (in == null) {
                    throw new IllegalStateException();
                }
                byte[] reply = in.readNBytes(CatalogWire.LIMIT + 1);
                if (!wire.valid("result-" + status, stamp, reply, connection.getHeaderField("X-Signature"))) {
                    throw new IllegalStateException();
                }
                var result = CatalogWire.JSON.readTree(reply);
                if (status != 200) {
                    throw new NovelProblem(result.required("code").textValue(), status,
                            result.path("retryable").asBoolean(), result.path("retryAfterMillis").asLong());
                }
                return result;
            }
        } catch (NovelProblem failure) {
            throw failure;
        } catch (Exception failure) {
            throw new NovelProblem("CATALOG_TRANSPORT", 503);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }
}
