package jp.co.translacat.domain.novel.episode.respository;
import java.util.*;
import jp.co.translacat.domain.common.enums.*;
import jp.co.translacat.domain.novel.episode.entity.*;
import org.springframework.stereotype.Component;

/** 소유자에게 한 번에 조회하고 동일 저장소 계약을 반환한다. */
@Component
@lombok.RequiredArgsConstructor
public class EpisodeContentRepository {
    private final catalog.CoreCatalog data;


    /** 회차 순서대로 원문·루비·기존 번역을 읽는다. */
    public List<EpisodeContent> findAllByEpisodeIdOrderBySequenceAsc(Long id) {
        return data.list("lines",id,null,null,EpisodeContent.class);
    }

    /** 지정한 표면형을 포함하는 행만 조회한다. */
    public List<EpisodeContent> findAllByContentContains(String value) {
        return data.list("matching",null,value,null,EpisodeContent.class);
    }

    /** 회차에 연결된 본문 행 수를 반환한다. */
    public int countByEpisodeId(Long id) {
        return data.count(id);
    }
}
