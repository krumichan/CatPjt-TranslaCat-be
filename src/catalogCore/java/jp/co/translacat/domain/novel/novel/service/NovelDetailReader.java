package jp.co.translacat.domain.novel.novel.service;

import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import jp.co.translacat.global.security.UserPrincipal;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.NovelProblem;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 상세 전용 소비자다. 비활성은 기존 저장소만 사용하고 활성 중 오류는 저장소 우회 없이 전파한다. */
@Component
public final class NovelDetailReader {
    private final DetailWire wire;
    private final URI endpoint;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate checks;

    /** 설정을 한 번 고정한다. 같은 루프백의 전용 제공자만 지정할 수 있다. */
    public NovelDetailReader(@Value("${novel.detail.remote-enabled:false}") boolean enabled,
            @Value("${novel.detail.port:0}") int port, @Value("${novel.detail.key:}") String key,
            JdbcTemplate jdbc, PlatformTransactionManager manager) {
        if (enabled && (port < 1 || port > 65535))
            throw new IllegalArgumentException("detail port");
        this.wire = enabled ? new DetailWire(key) : null;
        this.endpoint = URI.create("http://127.0.0.1:" + port + DetailWire.PATH);
        this.jdbc = jdbc;
        this.checks = new TransactionTemplate(manager);
        checks.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        checks.setTimeout(4);
    }

    boolean enabled() {
        return wire != null;
    }

    // 인증과 사용자 상태를 최신 판에서 검사한다. 외부 HTTP와 모델 실행을 잠금 안에서 수행하지 않는다.
    <T> T active(long actor, Supplier<T> action) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (actor <= 0 || auth == null || !auth.isAuthenticated()
                || !(auth.getPrincipal() instanceof UserPrincipal p) || !Long.valueOf(actor).equals(p.getId()))
            throw new NovelProblem("ACCOUNT_UNAVAILABLE", 403);

        // 기존 탈퇴 접수의 사용자 쓰기 잠금과 직렬화한다. 이전 JPA 스냅샷의 ACTIVE는 재사용하지 않는다.
        return checks.execute(status -> {
            var states = jdbc.queryForList("SELECT account_state FROM `user` WHERE id=? FOR SHARE",
                    String.class, actor);
            if (states.size() != 1 || !"ACTIVE".equals(states.getFirst()))
                throw new NovelProblem("ACCOUNT_UNAVAILABLE", 403);
            return action.get();
        });
    }

    // 한국어는 캐시 키에 쓰는 본인 사전만 받고 영어는 사전 원본을 받지 않는다.
    Map<String, String> terms(EpisodeKey key, long actor) {
        return fetch(new DetailWire.Query(actor, key.platform(), key.novel(), "ko", "", Map.of()));
    }

    // 사전은 소문자 키로 찾지만 목록 조회에는 기존 요청의 대소문자를 그대로 사용한다.
    Map<String, String> metadata(EpisodeKey key, long actor, String work, Map<String, String> raw, String policy) {
        return fetch(new DetailWire.Query(actor, key.platform(), work, "en", policy, raw));
    }

    // 호출 전과 수신 뒤 각각 확인한다. 실패와 미등록은 구분하고 단일 조회를 자동 재시도하지 않는다.
    private Map<String, String> fetch(DetailWire.Query q) {
        active(q.actor(), () -> true);
        HttpURLConnection connection = null;
        try {
            var stamp = Instant.now().getEpochSecond() + ":" + UUID.randomUUID();
            var body = DetailWire.JSON.writeValueAsBytes(q);
            if (body.length > DetailWire.LIMIT)
                throw new NovelProblem("NOVEL_SERVICE_UNAVAILABLE", 503);

            // 본문과 위임을 루프백 밖으로 전송할 수 있는 프록시와 리다이렉트를 차단한다.
            connection = (HttpURLConnection) endpoint.toURL().openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(700);
            connection.setReadTimeout(4000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(body.length);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("X-Detail-Stamp", stamp);
            connection.setRequestProperty("X-Detail-Signature", wire.sign("query", stamp, body));
            try (var output = connection.getOutputStream()) {
                output.write(body);
            }

            // 이전 응답, 불완전한 필드, 잘못된 개인 사전을 정상 공백 결과로 해석하지 않는다.
            int status = connection.getResponseCode();
            if (status == 500)
                throw new NovelProblem("PERSISTED_DATA_INVALID", 500);
            if (status != 200)
                throw new NovelProblem("NOVEL_SERVICE_UNAVAILABLE", 503);
            byte[] bytes;
            try (var stream = connection.getInputStream()) {
                bytes = stream.readNBytes(DetailWire.LIMIT + 1);
            }
            if (!wire.valid("result", stamp, bytes, connection.getHeaderField("X-Detail-Signature")))
                throw new NovelProblem("NOVEL_SERVICE_UNAVAILABLE", 503);
            var fields = Map.copyOf(DetailWire.JSON.readValue(bytes, DetailWire.Result.class).fields());
            if ("en".equals(q.language()) && !fields.isEmpty() && !fields.keySet().equals(q.raw().keySet()))
                throw new NovelProblem("NOVEL_SERVICE_UNAVAILABLE", 503);
            return active(q.actor(), () -> fields);
        } catch (NovelProblem problem) {
            throw problem;
        } catch (Exception failure) {
            throw new NovelProblem("NOVEL_SERVICE_UNAVAILABLE", 503);
        } finally {
            if (connection != null)
                connection.disconnect();
        }
    }
}
