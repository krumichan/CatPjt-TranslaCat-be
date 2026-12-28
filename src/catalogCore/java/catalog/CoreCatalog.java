package catalog;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.novel.novel.model.NovelContext;
import jp.co.translacat.domain.novel.novel.model.RawEpisodeContext;
import jp.co.translacat.domain.novel.translation.model.TranslationUnit;
import jp.co.translacat.global.utils.SecurityUtil;
import jp.co.translacat.novel.domain.NovelProblem;
import java.util.*;

/** 분리 빌드의 카탈로그 포트다. 외부 입력을 그대로 내부 요청으로 전달하지 않는다. */
public final class CoreCatalog {
    private final CatalogClient reads;
    private final CatalogClient writes;
    private final CoreWrites gate;
    private final ObjectMapper json = CatalogWire.JSON.copy().setVisibility(PropertyAccessor.ALL,
            JsonAutoDetect.Visibility.NONE).setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY);

    // 고정한 소유자 클라이언트만 사용한다. 내장 SQL 폴백은 없다.
    CoreCatalog(CatalogClient reads, CatalogClient writes, CoreWrites gate) {
        this.reads = reads;
        this.writes = writes;
        this.gate = gate;
    }

    /** 저장소의 고정된 조건과 단일 페이지를 원래 타입의 비관리 사본으로 변환한다. */
    public <T> List<T> list(String kind, Long id, String key, List<String> keys, Class<T> type) {
        var query = new HashMap<String,Object>();
        query.put("op","rows");
        query.put("kind",kind);
        query.put("id",id);
        query.put("key",key);
        query.put("keys",keys);
        var response = reads.call(query);
        if (!response.isArray()) {
            throw new NovelProblem("CATALOG_ROWS_INVALID",503);
        }
        return json.convertValue(response,json.getTypeFactory().constructCollectionType(List.class,type));
    }

    /** 단건 요청에서 중복된 결과를 임의로 선택하지 않는다. */
    public <T> Optional<T> one(String kind, Long id, String key, List<String> keys, Class<T> type) {
        var rows = list(kind,id,key,keys,type);
        if (rows.size() > 1) {
            throw new NovelProblem("CATALOG_ROWS_AMBIGUOUS",503);
        }
        return rows.stream().findFirst();
    }

    /** 원래 회차 본문 수를 DB에서 직접 집계한다. */
    public int count(Long id) {
        return reads.call(Map.of("op","rows","kind","count","id",id))
                .required(0).required("total").intValue();
    }

    // 번역 완료 여부와 관계없이 원문과 표시 문자열을 구분한다.
    private Object unit(TranslationUnit input) {
        if (input == null) {
            return null;
        }
        var map = new HashMap<String,Object>();
        map.put("rawJa",input.getRawJa());
        map.put("ja",input.getJa());
        map.put("ko",input.getKo());
        return map;
    }

    /** 수집한 한 페이지를 원래 순서대로 같은 소유자 거래에 넘긴다. */
    public void save(String kind, long parent, String genre, List<?> contents) {
        if (contents.isEmpty()) {
            return;
        }
        var items = new ArrayList<Map<String,Object>>();
        for (var item : contents) {
            var row = new HashMap<String,Object>();
            if (item instanceof NovelContext book) {
                row.put("id",book.getIdentifier());
                row.put("authorId",book.getAuthorIdentifier());
                row.put("genre",book.getGenreText());
                row.put("shortStory",book.isShortStory());
                row.put("title",unit(book.getTitle()));
                row.put("author",unit(book.getAuthor()));
                row.put("status",unit(book.getStatus()));
                row.put("synopsis",unit(book.getSynopsis()));
            } else if (item instanceof RawEpisodeContext episode) {
                row.put("id",episode.getIdentifier());
                row.put("sequence",episode.getSequence());
                row.put("title",unit(episode.getTitle()));
            } else {
                throw new IllegalArgumentException();
            }
            items.add(row);
        }
        var body = new HashMap<String,Object>();
        body.put("kind",kind);
        body.put("parent",parent);
        body.put("genre",genre);
        body.put("items",items);
        submit(body);
    }

    /** 사전 동기화에서 이미 확정한 표면형과 치환값만 원문 소유자에 전달한다. */
    public void ruby(String surface, String replacement) {
        submit(new HashMap<>(Map.of("kind","ruby","surface",surface,"replacement",replacement)));
    }

    // 공개 요청에 적힌 사용자 번호나 감사 문자열은 사용하지 않는다.
    private void submit(Map<String,Object> body) {
        var authentication = org.springframework.security.core.context.SecurityContextHolder
                .getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof jp.co.translacat.global.security.UserPrincipal actor)
                || actor.getId() == null || authentication.getAuthorities().stream()
                        .noneMatch(role -> role.getAuthority().equals("ROLE_ADMIN"))) {
            throw new NovelProblem("ACCOUNT_UNAVAILABLE",403);
        }
        body.put("op","batch");
        body.put("auditor", SecurityUtil.getAuditorIdentity());
        gate.submit(actor.getId(), () -> gate.send(actor.getId(),body));
    }
}
