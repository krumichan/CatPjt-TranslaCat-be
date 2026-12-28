package catalog;

import jp.co.translacat.domain.novelgateway.NovelWordbookOrigins.Titles;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.NovelProblem;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.Map;

/** 원제의 로컬 분기만 대체한다. 기존 Go 위임 분기는 유지한다. */
public final class CatalogOrigins {
    private final CatalogClient reader;
    private final JdbcTemplate core;

    // 인증한 Core 서비스만 이 어댑터를 생성한다.
    CatalogOrigins(CatalogClient reader, JdbcTemplate core) {
        this.reader = reader;
        this.core = core;
    }

    /**
     * 원제가 없을 때만 본인 이력으로 보완한다.
     * @param actor 기존 인증에서 얻은 사용자 번호
     * @param keys 원래 출처와 정규화된 키
     * @return 원래 표기별 표시할 제목
     * @throws NovelProblem 사이트 대응이 달라지거나 계정을 확인하지 못한 경우
     */
    public Map<String, Titles> lookup(long actor, Map<String, EpisodeKey> keys) {
        if (actor <= 0 || keys.size() > 30) {
            throw new NovelProblem("ACCOUNT_UNAVAILABLE", 403);
        }
        var result = new LinkedHashMap<String, Titles>();
        if (keys.isEmpty()) {
            return result;
        }

        // 원래 키는 Core에 보관하고 한 페이지를 한 번에 요청한다.
        var entries = new java.util.ArrayList<>(keys.entrySet());
        var items = keys.values().stream().map(key -> Map.of("platform", key.platform(),
                "novel", key.novel(), "episode", key.episode())).toList();
        var titles = reader.call(Map.of("op", "origins", "items", items));
        if (!titles.isArray() || titles.size() != entries.size()) {
            throw new NovelProblem("CATALOG_PAGE_INVALID", 503);
        }
        String row = "SELECT CAST(? AS UNSIGNED) AS pos,CAST(? AS UNSIGNED) AS site_id,"
                + "CONCAT('',?) AS code,CONCAT('',?) AS work_id,CONCAT('',?) AS episode_id";
        var params = new java.util.ArrayList<Object>();
        for (int i = 0; i < entries.size(); i++) {
            var key = entries.get(i).getValue();
            var title = titles.get(i);
            if (title.path("pos").asInt(-1) != i || title.path("site_id").asLong() <= 0) {
                throw new NovelProblem("CATALOG_PAGE_INVALID", 503);
            }
            params.add(i);
            params.add(title.get("site_id").longValue());
            params.add("kakuyomu".equals(key.platform()) ? "KAKUYOMU" : "SYOSETU");
            params.add(key.novel());
            params.add(key.episode());
        }

        // 제목이 빠진 부분만 최근 기록으로 보완한다. 원래 최신 시각 우선순위와 계정 제한을 유지한다.
        params.add(actor);
        String requested = String.join(" UNION ALL ", java.util.Collections.nCopies(entries.size(), row));
        var rows = core.queryForList("""
                SELECT r.pos,w.title AS work,h.title AS episode
                FROM (%s) r JOIN recent_site p ON p.id=r.site_id AND p.code=r.code
                JOIN user u ON u.id=? AND u.account_state='ACTIVE'
                LEFT JOIN recent_view w ON w.platform_id=p.id AND w.novel_id=r.work_id
                    AND w.user_id=u.id AND w.recent_view_type IN ('NOVEL','SHORT') AND w.episode_id IS NULL
                LEFT JOIN recent_view h ON h.platform_id=p.id AND h.novel_id=r.work_id
                    AND h.user_id=u.id AND h.recent_view_type='EPISODE' AND h.episode_id=r.episode_id
                ORDER BY r.pos,w.viewed_at DESC,h.viewed_at DESC
                """.formatted(requested), params.toArray());
        for (var recent : rows) {
            int index = ((Number) recent.get("pos")).intValue();
            var title = titles.get(index);
            String work = field(title.required("work").textValue(), recent.get("work"));
            String episode = field(title.required("episode").textValue(), recent.get("episode"));
            result.putIfAbsent(entries.get(index).getKey(), new Titles(work, work.equals(episode) ? "" : episode));
        }
        if (result.size() != entries.size()) {
            throw new NovelProblem("ACCOUNT_OR_SITE_UNAVAILABLE", 503);
        }
        return result;
    }

    // SQL NULLIF와 동일하게 빈 문자열 여부를 먼저 검사한 뒤 양 끝의 공백을 제거한다.
    private String field(String raw, Object history) {
        return (raw.isEmpty() && history != null ? history.toString() : raw).strip();
    }
}
