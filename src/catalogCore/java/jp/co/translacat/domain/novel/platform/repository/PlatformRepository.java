package jp.co.translacat.domain.novel.platform.repository;
import java.util.*;
import jp.co.translacat.domain.common.enums.*;
import jp.co.translacat.domain.novel.platform.entity.*;
import org.springframework.stereotype.Component;

/** 소유자에게 한 번에 조회하고 동일 저장소 계약을 반환한다. */
@Component
@lombok.RequiredArgsConstructor
public class PlatformRepository {
    private final catalog.CoreCatalog data;


    /** 등록된 사이트를 조회한다. */
    public List<Platform> findAll() {
        return data.list("sites",null,null,null,Platform.class);
    }

    /** 사이트 코드에 연결된 메타데이터를 조회한다. */
    public Optional<Platform> findByCode(PlatformCode code) {
        return data.one("site",null,code.name(),null,Platform.class);
    }
}
