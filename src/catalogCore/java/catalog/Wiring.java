package catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.novel.infrastructure.persistence.NovelTocStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** 요청별로 주체를 선택하고 고정 연결·권한만 공유한다. */
public final class Wiring {
    private final JdbcTemplate jdbc;
    private final CatalogClient origin;
    private final CatalogClient read;
    private final CatalogClient write;
    private final CoreWrites gate;

    /** 소유자 초기 응답과 확인된 이력의 사이트 식별자가 다르면 서비스 등록을 거부한다. */
    public Wiring(JdbcTemplate jdbc,int port,String origins,String reader,String writer,String eraser,String generation) {
        this.jdbc = jdbc;
        origin = new CatalogClient(port,"origins",origins);
        read = new CatalogClient(port,"read",reader);
        write = new CatalogClient(port,"write",writer);
        var erase = new CatalogClient(port,"erase",eraser);
        gate = new CoreWrites(jdbc,write,erase);

        // 읽기 한 종류만 정상인 잘못된 결합은 첫 저장 또는 탈퇴 요청 전에 거부한다.
        for (var item : java.util.Map.of("origins",origin,"read",read,"write",write,"erase",erase).entrySet()) {
            try {
                var reply = item.getValue().call(java.util.Map.of("op","probe"));
                if (!generation.equals(reply.required("generation").textValue())
                        || !item.getKey().equals(reply.required("scope").textValue())) {
                    throw new IllegalStateException("CATALOG_BINDING");
                }
            } catch (RuntimeException failure) {
                throw new IllegalStateException("CATALOG_BINDING",failure);
            }
        }

        var sites = read.call(java.util.Map.of("op","rows","kind","sites"));
        var mapping = jdbc.queryForList("SELECT id,code FROM recent_site");
        if (sites.isEmpty() || mapping.size() != sites.size()) {
            throw new IllegalStateException("CATALOG_SITE_COUNT");
        }
        for (var site : sites) {
            if (mapping.stream().noneMatch(pair -> pair.get("code").equals(site.required("code").textValue())
                    && ((Number)pair.get("id")).longValue() == site.required("id").longValue())) {
                throw new IllegalStateException("CATALOG_SITE_BINDING");
            }
        }
    }

    /** 작품 메타데이터와 회차 처리 포트를 제공한다. */
    public CoreCatalog data() {
        return new CoreCatalog(read,write,gate);
    }

    /** 이력 결합에는 원제 전용 키만 제공한다. */
    public CatalogOrigins origins() {
        return new CatalogOrigins(origin,jdbc);
    }

    /** 종료 콜백과 감사 처리가 같은 배출 상태를 사용한다. */
    public CoreWrites gate() {
        return gate;
    }

    /** 내장과 같은 키 인코딩을 사용하되 처리 명령은 소유자에게만 전송한다. */
    public NovelTocStore toc(ObjectMapper json,PlatformTransactionManager tx) {
        return new RemoteToc(jdbc,json,tx,read,write);
    }
}
