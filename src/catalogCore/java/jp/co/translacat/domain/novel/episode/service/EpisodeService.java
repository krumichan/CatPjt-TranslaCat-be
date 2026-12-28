package jp.co.translacat.domain.novel.episode.service;

import jakarta.persistence.EntityNotFoundException;
import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.novel.episode.dto.EpisodeResponseDto;
import jp.co.translacat.domain.novel.episode.entity.Episode;
import jp.co.translacat.domain.novel.episode.entity.EpisodeContent;
import jp.co.translacat.domain.novel.episode.model.EpisodeContentContext;
import jp.co.translacat.domain.novel.episode.model.EpisodeDetailContext;
import jp.co.translacat.domain.novel.episode.respository.EpisodeContentRepository;
import jp.co.translacat.domain.novel.episode.respository.EpisodeRepository;
import jp.co.translacat.domain.novel.novel.entity.Novel;
import jp.co.translacat.domain.novel.novel.model.RawEpisodeContext;
import jp.co.translacat.domain.novel.translation.model.TranslationUnit;
import jp.co.translacat.domain.user.enums.RecentViewType;
import jp.co.translacat.domain.user.service.RecentViewService;
import jp.co.translacat.global.utils.TransactionUtil;
import jp.co.translacat.infrastructure.client.ai.TranslationExecutor;
import jp.co.translacat.infrastructure.client.ai.common.TranslationType;
import jp.co.translacat.infrastructure.client.ai.server.AiRuleType;
import jp.co.translacat.infrastructure.japanese.FuriganaProcessor;
import jp.co.translacat.novel.infrastructure.japanese.NovelRubyFormatter;
import jp.co.translacat.infrastructure.scraping.common.strategy.EpisodeStrategy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class EpisodeService {
    private final EpisodeRepository episodeRepository;
    private final EpisodeContentRepository episodeContentRepository;

    private final List<EpisodeStrategy> strategies;

    private final EpisodeSafeSaver episodeSafeSaver;
    private final EpisodeContentSafeSaver episodeContentSafeSaver;
    @org.springframework.beans.factory.annotation.Autowired
    private catalog.CoreWrites catalogWrites;
    private final RecentViewService recentViewService;

    private final TranslationExecutor translationExecutor;
    private final FuriganaProcessor furiganaProcessor;
    private final NovelRubyFormatter rubyFormatter;

    private final int BATCH_SIZE = 1;

    public Optional<Episode> findEpisode(Long novelId, String identifier) {
        return this.episodeRepository.findByNovelIdAndIdentifier(novelId, identifier);
    }

    public List<Episode> findEpisodes(Long novelId, List<String> identifiers) {
        return this.episodeRepository.findAllByNovelIdAndIdentifierInOrderByIdentifierAsc(novelId, identifiers);
    }

    public List<EpisodeContent> findEpisodeContents(Long episodeId) {
        return this.episodeContentRepository.findAllByEpisodeIdOrderBySequenceAsc(episodeId);
    }

    public List<EpisodeContent> findAllByContentContains(String content) {
        return this.episodeContentRepository.findAllByContentContains(content);
    }

    public int countEpisodeContents(Long episodeId) {
        return this.episodeContentRepository.countByEpisodeId(episodeId);
    }

    private Optional<EpisodeStrategy> strategy(PlatformCode platformCode) {
        return strategies.stream().filter(s -> s.getPlatformCode() == platformCode).findFirst();
    }

    /**
     * 플랫폼별 회차 수집 전략을 선택해 원문 상세와 페이지 이동 정보를 읽는다.
     * @param platformCode 원문을 제공하는 플랫폼
     * @param pattern 해당 플랫폼의 회차 URL 템플릿
     * @param urlArgs 템플릿을 채울 작품·회차 식별 정보
     * @return 수집한 회차 상세
     * @throws EntityNotFoundException 플랫폼에 연결된 수집 전략이 없을 때
     */
    public EpisodeDetailContext scrapeEpisodeDetail(PlatformCode platformCode, String pattern, String... urlArgs) {
        EpisodeStrategy strategy =
                this.strategy(platformCode)
                        .orElseThrow(() -> new EntityNotFoundException("지원하지 않는 플랫폼입니다: " + platformCode));

        // 같은 전략으로 URL을 구성하고 파싱해야 플랫폼별 식별자 형식이 일치한다.
        String url = strategy.getUrl(pattern, urlArgs);
        return strategy.scrape(url);
    }

    /**
     * 수집한 회차를 현재 작품에 연결하고 본문 번역을 재사용하거나 변경된 조각만 새로 번역한다.
     * @param platformCode 최근 본 목록의 플랫폼 식별자
     * @param existingNovel 이미 저장된 작품
     * @param scrappedEpisodeDetail 대상 회차 메타데이터와 본문, 이동 정보
     * @return 현재 요청에서 사용할 회차 본문과 페이지 이동 응답. 최근 본 목록을 기록하고 필요한 본문은 커밋 후 저장한다.
     */
    @Transactional
    public EpisodeResponseDto processEpisodeTranslation(
            PlatformCode platformCode, Novel existingNovel, EpisodeDetailContext scrappedEpisodeDetail) {
        // 본문과 조회 기록에 필요한 회차 ID를 확보한다. 제목 메타데이터는 별도 트랜잭션에서 먼저 저장한다.
        List<RawEpisodeContext> rawEpisodeContexts =
                scrappedEpisodeDetail.getNovelDetailContext().getRawEpisodeContexts();
        RawEpisodeContext rawEpisodeContext = rawEpisodeContexts.getFirst();
        Episode maybeEpisode = this.findEpisode(existingNovel.getId(), rawEpisodeContext.getIdentifier()).orElse(null);
        Episode existingEpisode = this.saveAndGetEpisode(existingNovel, maybeEpisode, rawEpisodeContext);

        // 저장된 회차의 제목과 식별자로 사용자 열람 이력을 기록한다.
        this.recentViewService.save(platformCode, RecentViewType.EPISODE, existingNovel.getIdentifier(),
                existingEpisode.getIdentifier(), existingEpisode.getTitle(), existingEpisode.getTitleJa(),
                existingEpisode.getTitleKo());

        // 번역 요청 전 저장 기준 지문과 순번별 결과를 확보한다. 지문은 커밋 후 다른 요청의 저장분을 덮어쓰지 않도록 쓰인다.
        List<EpisodeContent> existingEpisodeContents = this.findEpisodeContents(existingEpisode.getId());
        String expectedSnapshot = EpisodeContentSnapshot.fingerprint(existingEpisodeContents);
        Map<Integer, EpisodeContent> existingEpisodeContentsMap =
                existingEpisodeContents.stream()
                        .filter(content -> content.getContent() != null && !content.getContent().trim().isEmpty())
                        .collect(Collectors.toMap(
                                EpisodeContent::getSequence, r -> r, (oldValue, newValue) -> oldValue));

        // 순번별로 새 원문과 저장 상태를 비교해 번역을 재사용할 조각과 다시 처리할 조각을 나눈다.
        List<TranslationUnit> dirtyUnits = new ArrayList<>();

        // 빈 조각은 응답 위치를 보존하고 외부 요청에서는 제외한다.
        List<EpisodeContentContext> scrappedEpisodeContents = scrappedEpisodeDetail.getEpisodeContentContexts();
        for (EpisodeContentContext ctx : scrappedEpisodeContents) {
            // 공백 스킵.
            if (ctx.getContent().getRawJa().isEmpty()) {
                ctx.getContent().setEmpty();
                continue;
            }

            // 기존 내용이 DB에 있는지 조회.
            EpisodeContent existing = existingEpisodeContentsMap.get(ctx.getSequence());

            // 재사용할 수 없는 조각은 일본어 표시를 구성한 후 번역 요청에 포함한다.
            if (Objects.isNull(existing)
                    || !existing.getContent().equals(ctx.getContent().getRawJa())
                    || existing.isTranslationRequired()) {
                // 번역 필요 데이터 수집.
                List<TranslationUnit> currentUnits = ctx.getAllUnit();

                // ja ruby 설정.
                currentUnits.forEach(unit -> unit.setJa(furiganaProcessor.convertToRuby(unit.getRawJa())));

                // 번역 대상에 추가.
                dirtyUnits.addAll(currentUnits);
                continue;
            }

            // 순번의 원문과 번역 품질이 그대로면 저장된 언어별 결과를 응답 문맥에 재사용한다.
            ctx.getContent().setTranslated(existing.getContentJa(), existing.getContentKo());
        }

        // 재사용할 수 없는 조각을 모두 모은 뒤 번역 서비스에 전달한다.
        if (!dirtyUnits.isEmpty()) {
            this.translationExecutor.execute(dirtyUnits, AiRuleType.EPISODE, TranslationType.AI_SERVER);
        }

        // 변경 분량과 조각 개수를 확인해 저장 필요성을 판단한다. 본문 갱신은 상위 트랜잭션이 성공한 뒤 시작한다.
        int existingEpisodeContentsCount = this.countEpisodeContents(existingEpisode.getId());
        if (!dirtyUnits.isEmpty() || existingEpisodeContentsCount != scrappedEpisodeContents.size()) {
            List<EpisodeContent> contents = scrappedEpisodeContents.stream()
                                                    .map(ctx
                                                            -> EpisodeContent.create(existingEpisode, ctx.getSequence(),
                                                                    ctx.getContent().getRawJa(),
                                                                    ctx.getContent().getJa(), ctx.getContent().getKo()))
                                                    .toList();
            catalogWrites.onCommit(platformCode,existingNovel.getIdentifier(),existingEpisode.getIdentifier(),
                    contents,expectedSnapshot);
        }

        // 원문 순서와 현재 언어별 결과로 즉시 읽을 수 있는 회차 응답을 만든다.
        return EpisodeResponseDto.of(scrappedEpisodeDetail.getEpisodePagerContext(),
                TranslationUnit.of(
                        existingEpisode.getTitle(), existingEpisode.getTitleJa(), existingEpisode.getTitleKo()),
                scrappedEpisodeContents, rubyFormatter);
    }

    /**
     * 기존 회차와 수집 결과를 대조하고 필요한 제목을 번역한 뒤 회차를 저장한다.
     * @param novel 회차를 연결할 저장된 작품
     * @param episode 이전에 저장한 회차. 최초 요청이면 null
     * @param ctx 수집한 회차 식별자와 제목
     * @return 별도 트랜잭션에서 저장을 마친 회차
     */
    public Episode saveAndGetEpisode(Novel novel, Episode episode, RawEpisodeContext ctx) {
        // 기존 회차가 있으면 바뀐 제목만 골라 저장된 번역을 재사용한다.
        List<TranslationUnit> dirtyUnits =
                new ArrayList<>(Objects.isNull(episode) ? ctx.getAllUnit() : ctx.compareAndGetDirtyUnits(episode));

        // 변경된 원문부터 일본어 표기에 필요한 루비를 채운다.
        dirtyUnits.forEach(unit -> unit.setJa(furiganaProcessor.convertToRuby(unit.getRawJa())));

        // 번역 결과가 회차와 함께 저장되도록 저장 전에 동기 요청을 끝낸다.
        if (!dirtyUnits.isEmpty()) {
            this.translationExecutor.executeDirect(dirtyUnits, AiRuleType.NOVEL);
        }

        // 호출자가 후속 본문 저장에서 사용할 수 있도록 회차 저장 결과를 반환한다.
        return episodeSafeSaver.saveEpisode(novel, ctx);
    }
}
