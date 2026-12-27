package jp.co.translacat.domain.novel.episode.service;

import jp.co.translacat.domain.novel.episode.entity.Episode;
import jp.co.translacat.domain.novel.episode.respository.EpisodeRepository;
import jp.co.translacat.domain.novel.novel.entity.Novel;
import jp.co.translacat.domain.novel.novel.model.RawEpisodeContext;
import jp.co.translacat.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class EpisodeSafeSaver {
    private final catalog.CoreCatalog data;
    private final EpisodeRepository episodeRepository;

    /**
     * 한 회차를 새 트랜잭션에 저장하고 대응하는 엔티티를 반환한다.
     * 같은 인스턴스의 일괄 저장 메서드를 직접 호출해 완료한 뒤 첫 결과를 꺼낸다.
     * @throws BusinessException 저장 또는 결과 확인 중 예외가 발생했을 때
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Episode saveEpisode(Novel novel, RawEpisodeContext context) {
        try {
            return this.saveEpisodes(novel, List.of(context)).get().getFirst();
        } catch (Exception e) {
            throw new BusinessException("Failed to save episodes...");
        }
    }

    /**
     * 소설의 회차들을 식별자로 찾아 갱신하거나 생성한 뒤 입력 순서대로 반환한다.
     * 소유자 커밋 완료 후 반환하며, 변경이 없는 회차도 결과에 포함한다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public CompletableFuture<List<Episode>> saveEpisodes(Novel novel, List<RawEpisodeContext> contextList) {

        data.save("episodes",novel.getId(),null,contextList);
        var keys = contextList.stream().map(RawEpisodeContext::getIdentifier).toList();
        var saved = episodeRepository.findAllByNovelIdAndIdentifierInOrderByIdentifierAsc(novel.getId(),keys);
        var ordered = saved.stream().collect(Collectors.toMap(Episode::getIdentifier, item -> item));
        return CompletableFuture.completedFuture(keys.stream().map(k -> java.util.Objects.requireNonNull(ordered.get(k))).toList());
    }
}
