package jp.co.translacat.domain.novel.platform.repository;
import java.util.*;
import jp.co.translacat.domain.common.enums.*;
import jp.co.translacat.domain.novel.platform.entity.*;
import org.springframework.stereotype.Component;

/** 소유자에게 한 번에 조회하고 동일 저장소 계약을 반환한다. */
@Component
@lombok.RequiredArgsConstructor
public class PlatformUrlTemplateRepository {
    private final catalog.CoreCatalog data;


    /** 원래 사이트·용도의 URL 템플릿을 조회한다. */
    public Optional<PlatformUrlTemplate> findByPlatformIdAndUrlType(Long id, PlatformUrlType type) {
        return data.one("url",id,type.name(),null,PlatformUrlTemplate.class);
    }
}
