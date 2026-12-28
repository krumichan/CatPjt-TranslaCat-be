package jp.co.translacat.domain.novel.episode.respository;
import java.util.*;
import jp.co.translacat.domain.common.enums.*;
import jp.co.translacat.domain.novel.episode.entity.*;
import org.springframework.stereotype.Component;

/** 소유자에게 한 번에 조회하고 동일 저장소 계약을 반환한다. */
@Component
@lombok.RequiredArgsConstructor
public class EpisodeRepository {
    private final catalog.CoreCatalog data;


    /** 부모 키와 식별자로 단건을 확인한다. */
    public Optional<Episode> findByNovelIdAndIdentifier(Long id,String key) {
        return data.one("episodes",id,null,List.of(key),Episode.class);
    }

    /** 페이지 안의 식별자 전부를 한 번에 조회한다. */
    public List<Episode> findAllByNovelIdAndIdentifierInOrderByIdentifierAsc(Long id,List<String> keys) {
        return data.list("episodes",id,null,keys,Episode.class);
    }
}
