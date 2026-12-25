package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.utils.ResponseUtil;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import jp.co.translacat.infrastructure.novel.client.NovelServiceClient;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.NovelProblem;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 단어장 한 페이지의 소설 출처를 본문 수집이나 추가 번역 없이 읽는다. */
@RestController
public class NovelWordbookOrigins {
    private static final int PAGE_LIMIT = 30;
    private static final String ORIGINS_PATH = "/internal/v1/novel/wordbook/origins";
    private final JdbcTemplate jdbc;
    private final Optional<NovelServiceClient> remote;

    /** 기존 단일 DB 구성은 소설 제목과 본인 열람 이력을 함께 조회한다. */
    public NovelWordbookOrigins(JdbcTemplate jdbc) {
        this(jdbc, Optional.empty(), false, false);
    }

    /**
     * 원격 리더를 먼저 배포한 환경에서도 제목 전환은 별도로 선택한다.
     * @param jdbc 플랫폼과 계정별 열람 이력을 보유한 Core 연결
     * @param client 원격 리더 모드에서 등록되는 위임 JWT 클라이언트
     * @param nativeEnabled 원격 리더 사용 여부
     * @param remoteOriginsEnabled 원제 API 준비를 확인한 환경에서만 켜는 추가 설정
     * @throws IllegalStateException 두 설정을 켰지만 위임 클라이언트가 없는 경우
     */
    @Autowired
    public NovelWordbookOrigins(JdbcTemplate jdbc, Optional<NovelServiceClient> client,
            @Value("${novel.gateway.native-enabled:false}") boolean nativeEnabled,
            @Value("${novel.gateway.remote-origins-enabled:false}") boolean remoteOriginsEnabled) {
        this.jdbc = jdbc;

        // 전환 후 연결 누락을 기존 소설 테이블 접근으로 우회하지 않는다.
        if (nativeEnabled && remoteOriginsEnabled && client.isEmpty()) {
            throw new IllegalStateException("Remote novel origins require the novel service client.");
        }
        this.remote = nativeEnabled && remoteOriginsEnabled ? client : Optional.empty();
    }

    /** 주소와 별개로 표시할 일본어 원제. 원문을 얻지 못한 필드는 빈 문자열로 둔다. */
    public record Titles(String work, String episode) {}

    /** 인증 계정의 열람 기록과 공개 작품·회차 제목만 반환한다. */
    @PostMapping("/api/v1/novel/wordbook/origins")
    public ResponseEntity<ResponseDto<Map<String, Titles>>> lookup(@RequestBody List<String> sources) {
        long actor = NovelReaderFacade.actor();
        if (sources == null || sources.size() > PAGE_LIMIT) {
            throw new NovelGatewayException(400, "NOVEL_REQUEST_INVALID", false);
        }

        // 화면의 문장 위치는 조회 키에서 제외한다. 과거 주소 형식도 플랫폼 별칭을 정규화한다.
        Map<String, EpisodeKey> keys = new LinkedHashMap<>();
        for (String source : sources) {
            if (source == null || source.length() > 80) {
                continue;
            }
            String[] parts = source.split("/", -1);
            if (parts.length != 3) {
                continue;
            }
            try {
                keys.put(source, new EpisodeKey(parts[0], parts[1], parts[2]));
            } catch (NovelProblem ignored) {
                // 지원하지 않는 과거 출처 한 건 때문에 다른 항목까지 누락하지 않는다.
            }
        }

        // 인증과 입력 정규화를 마친 후 기동 시 확정한 한 경로에서만 제목을 읽는다.
        Map<String, Titles> result = keys.isEmpty() ? Map.of() : remote
                .map(client -> remoteTitles(keys, actor, client))
                .orElseGet(() -> findTitles(keys, actor, true));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ResponseUtil.ok(result));
    }

    // 공개 제목이 없는 항목만 조회한다. 원격에서 보낸 다른 키와 다른 계정의 기록은 사용하지 않는다.
    private Map<String, Titles> remoteTitles(Map<String, EpisodeKey> keys, long actor, NovelServiceClient client) {
        JsonNode titles = requestTitles(keys, actor, client);

        Map<String, EpisodeKey> missing = new LinkedHashMap<>();
        keys.forEach((source, key) -> {
            JsonNode pair = titles.path(source);
            if (pair.path("work").asText("").isBlank()
                    || (!"short".equals(key.episode()) && pair.path("episode").asText("").isBlank())) {
                missing.put(source, key);
            }
        });

        // 원격에 누락된 필드만 본인 기록으로 채우고, 단편과 같은 제목의 중복 표시는 생략한다.
        Map<String, Titles> history = missing.isEmpty() ? Map.of() : findTitles(missing, actor, false);
        Map<String, Titles> result = new LinkedHashMap<>();
        keys.forEach((source, key) -> {
            JsonNode pair = titles.path(source);
            Titles recent = history.getOrDefault(source, new Titles("", ""));
            String work = pair.path("work").asText("").strip();
            String episode = pair.path("episode").asText("").strip();
            if (work.isEmpty()) {
                work = recent.work();
            }
            if (episode.isEmpty()) {
                episode = recent.episode();
            }
            result.put(source, new Titles(work, "short".equals(key.episode()) || work.equals(episode) ? "" : episode));
        });
        return result;
    }

    // 공개 원제만 한 번 요청한다. 구버전 또는 장애로 비어 있는 필드는 본인의 이력에서만 보완한다.
    private JsonNode requestTitles(Map<String, EpisodeKey> keys, long actor, NovelServiceClient client) {
        try {
            return client.post(actor, ORIGINS_PATH, keys.keySet());
        } catch (NovelGatewayException failure) {
            if (!canUseHistory(failure)) {
                throw failure;
            }
            return MissingNode.getInstance();
        }
    }

    // 클라이언트가 내부 401·403을 502로 바꾸므로 상태만 보고 인증 실패를 정상 응답으로 바꾸지 않는다.
    private static boolean canUseHistory(NovelGatewayException failure) {
        String code = failure.code();
        if ("NOVEL_INTERNAL_AUTH_FAILED".equals(code) || "NOVEL_ADMIN_REQUIRED".equals(code)
                || "ACCOUNT_UNAVAILABLE".equals(code) || "NOVEL_GATEWAY_INTERRUPTED".equals(code)
                || "NOVEL_REDIRECT_REJECTED".equals(code)) {
            return false;
        }

        // 권한을 감춘 NOVEL_NOT_FOUND와 실제 라우트 미지원 응답을 구별한다.
        int status = failure.status();
        if (status == 404) {
            return "ROUTE_NOT_FOUND".equals(code) || "NOVEL_UPSTREAM_ERROR".equals(code);
        }
        return status == 429 || (status >= 500 && status < 600);
    }

    // 문장 수와 관계없이 한 번만 조회한다. 사용자 입력은 모두 바인드하고 계정 조건은 두 이력에 각각 둔다.
    private Map<String, Titles> findTitles(Map<String, EpisodeKey> keys, long actor, boolean local) {
        // 바인드 변수만 있는 파생 테이블에서도 출처와 긴 ID가 문자열임을 드라이버에 명시한다.
        String row = "SELECT CONCAT('', ?) AS src, CONCAT('', ?) AS site, "
                + "CONCAT('', ?) AS work_id, CONCAT('', ?) AS episode_id";
        String requested = String.join(" UNION ALL ", Collections.nCopies(keys.size(), row));
        List<Object> params = new ArrayList<>();
        keys.forEach((source, key) -> {
            params.add(source);
            params.add("kakuyomu".equals(key.platform()) ? "KAKUYOMU" : "SYOSETU");
            params.add(key.novel());
            params.add(key.episode());
        });
        params.add(actor);
        params.add(actor);

        // 목차를 거치지 않은 회차는 본인의 열람 제목으로 보완한다. 단편은 작품명만 표시한다.
        String sql = (local ? """
                SELECT r.src,
                       COALESCE(NULLIF(n.title, ''), w.title, '') AS work_name,
                       COALESCE(NULLIF(e.title, ''), h.title, '') AS episode_name
                FROM (%s) r
                JOIN platform p ON p.code = r.site
                LEFT JOIN novel n ON n.platform_id = p.id AND n.identifier = r.work_id
                LEFT JOIN episode e ON e.novel_id = n.id AND e.identifier = r.episode_id
                """ : """
                SELECT r.src, COALESCE(w.title, '') AS work_name, COALESCE(h.title, '') AS episode_name
                FROM (%s) r
                JOIN platform p ON p.code = r.site
                """).formatted(requested) + """
                LEFT JOIN recent_view w ON w.platform_id = p.id AND w.novel_id = r.work_id
                    AND w.user_id = ? AND w.recent_view_type IN ('NOVEL','SHORT') AND w.episode_id IS NULL
                LEFT JOIN recent_view h ON h.platform_id = p.id AND h.novel_id = r.work_id
                    AND h.user_id = ? AND h.recent_view_type = 'EPISODE' AND h.episode_id = r.episode_id
                ORDER BY w.viewed_at DESC, h.viewed_at DESC
                """;
        Map<String, Titles> result = new LinkedHashMap<>();
        jdbc.query(sql, rs -> {
            String source = rs.getString("src");
            String work = rs.getString("work_name").strip();
            String episode = rs.getString("episode_name").strip();
            result.putIfAbsent(source, new Titles(work, local && work.equals(episode) ? "" : episode));
        }, params.toArray());
        return result;
    }
}
