package jp.co.translacat.domain.novel.author.repository;
import java.util.*;
import jp.co.translacat.domain.common.enums.*;
import jp.co.translacat.domain.novel.author.entity.*;
import org.springframework.stereotype.Component;

/** 소유자에게 한 번에 조회하고 동일 저장소 계약을 반환한다. */
@Component
@lombok.RequiredArgsConstructor
public class AuthorRepository {
    private final catalog.CoreCatalog data;


    /** 부모 키와 식별자로 단건을 확인한다. */
    public Optional<Author> findByPlatformIdAndIdentifier(Long id,String key) {
        return data.one("authors",id,null,List.of(key),Author.class);
    }

    /** 페이지 안의 식별자 전부를 한 번에 조회한다. */
    public List<Author> findAllByPlatformIdAndIdentifierIn(Long id,List<String> keys) {
        return data.list("authors",id,null,keys,Author.class);
    }
}
