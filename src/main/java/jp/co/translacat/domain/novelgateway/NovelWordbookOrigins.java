package jp.co.translacat.domain.novelgateway;

import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.utils.ResponseUtil;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.NovelProblem;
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

/** 단어장 한 페이지의 소설 출처를 본문 수집이나 추가 번역 없이 읽는다. */
@RestController
public class NovelWordbookOrigins {
    private static final int PAGE_LIMIT = 30;
    private final JdbcTemplate jdbc;

    /** 기존 소설·열람 기록이 있는 공용 DB를 사용한다. */
    public NovelWordbookOrigins(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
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

        Map<String, Titles> result = keys.isEmpty() ? Map.of() : findTitles(keys, actor);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ResponseUtil.ok(result));
    }

    // 문장 수와 관계없이 한 번만 조회한다. 사용자 입력은 모두 바인드하고 계정 조건은 두 이력에 각각 둔다.
    private Map<String, Titles> findTitles(Map<String, EpisodeKey> keys, long actor) {
        String row = "SELECT ? AS src, ? AS site, ? AS work_id, ? AS episode_id";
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
        String sql = """
                SELECT r.src,
                       COALESCE(NULLIF(n.title, ''), w.title, '') AS work_name,
                       COALESCE(NULLIF(e.title, ''), h.title, '') AS episode_name
                FROM (%s) r
                JOIN platform p ON p.code = r.site
                LEFT JOIN novel n ON n.platform_id = p.id AND n.identifier = r.work_id
                LEFT JOIN episode e ON e.novel_id = n.id AND e.identifier = r.episode_id
                LEFT JOIN recent_view w ON w.platform_id = p.id AND w.novel_id = r.work_id
                    AND w.user_id = ? AND w.recent_view_type IN ('NOVEL','SHORT') AND w.episode_id IS NULL
                LEFT JOIN recent_view h ON h.platform_id = p.id AND h.novel_id = r.work_id
                    AND h.user_id = ? AND h.recent_view_type = 'EPISODE' AND h.episode_id = r.episode_id
                ORDER BY w.viewed_at DESC, h.viewed_at DESC
                """.formatted(requested);
        Map<String, Titles> result = new LinkedHashMap<>();
        jdbc.query(sql, rs -> {
            String source = rs.getString("src");
            String work = rs.getString("work_name").strip();
            String episode = rs.getString("episode_name").strip();
            result.putIfAbsent(source, new Titles(work, work.equals(episode) ? "" : episode));
        }, params.toArray());
        return result;
    }
}
