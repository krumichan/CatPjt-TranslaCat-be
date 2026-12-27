package jp.co.translacat.domain.novel.genre.repository;
import java.util.*;
import jp.co.translacat.domain.common.enums.*;
import jp.co.translacat.domain.novel.genre.entity.*;
import org.springframework.stereotype.Component;

/** 소유자에게 한 번에 조회하고 동일 저장소 계약을 반환한다. */
@Component
@lombok.RequiredArgsConstructor
public class GenreRepository {
    private final catalog.CoreCatalog data;


    /** 같은 사이트의 장르만 반환한다. */
    public List<Genre> findAllByPlatformId(Long id) {
        return data.list("genres",id,null,null,Genre.class);
    }

    /** 식별자에 해당하는 장르 하나를 찾는다. */
    public Optional<Genre> findByIdentifier(String key) {
        return data.one("genre",null,key,null,Genre.class);
    }

    /** 접미사를 전체 문자열로 비교한다. */
    public Optional<Genre> findByPlatformIdAndNameEndsWith(Long id,String key) {
        return data.one("suffix",id,key,null,Genre.class);
    }
}
