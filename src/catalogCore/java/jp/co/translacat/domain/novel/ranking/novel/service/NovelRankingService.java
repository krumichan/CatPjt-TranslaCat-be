package jp.co.translacat.domain.novel.ranking.novel.service;

import jakarta.persistence.EntityNotFoundException;
import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.common.enums.PlatformUrlType;
import jp.co.translacat.domain.novel.novel.entity.Novel;
import jp.co.translacat.domain.novel.novel.model.NovelContext;
import jp.co.translacat.domain.novel.novel.service.NovelSafeSaver;
import jp.co.translacat.domain.novel.novel.service.NovelService;
import jp.co.translacat.domain.novel.platform.entity.Platform;
import jp.co.translacat.domain.novel.platform.entity.PlatformUrlTemplate;
import jp.co.translacat.domain.novel.platform.service.PlatformService;
import jp.co.translacat.domain.novel.ranking.novel.dto.NovelRankingPageResponseDto;
import jp.co.translacat.domain.novel.ranking.novel.dto.NovelRankingPeriodResponseDto;
import jp.co.translacat.domain.novel.ranking.novel.model.NovelRankingContext;
import jp.co.translacat.domain.novel.translation.model.TranslationUnit;
import jp.co.translacat.global.utils.TransactionUtil;
import jp.co.translacat.infrastructure.client.ai.TranslationExecutor;
import jp.co.translacat.infrastructure.client.ai.common.TranslationType;
import jp.co.translacat.infrastructure.client.ai.server.AiRuleType;
import jp.co.translacat.infrastructure.japanese.FuriganaProcessor;
import jp.co.translacat.infrastructure.scraping.common.strategy.NovelRankingStrategy;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class NovelRankingService {
    @org.springframework.beans.factory.annotation.Autowired
    private catalog.CoreWrites catalogWrites;
    private final List<NovelRankingStrategy> strategies;

    private final PlatformUrlType URL_TYPE = PlatformUrlType.RANKING;

    private final PlatformService platformService;
    private final NovelService novelService;

    private final NovelSafeSaver novelSafeSaver;

    private final TranslationExecutor translationExecutor;
    private final FuriganaProcessor furiganaProcessor;

    private Optional<NovelRankingStrategy> strategy(PlatformCode platformCode) {
        return strategies.stream().filter(s -> s.getPlatformCode() == platformCode).findFirst();
    }

    public List<NovelRankingPeriodResponseDto> periods(PlatformCode platformCode) {
        return this.strategy(platformCode)
                .map(NovelRankingStrategy::getPeriods)
                .orElseThrow(() -> new EntityNotFoundException("지원하지 않는 플랫폼입니다: " + platformCode));
    }

    /**
     * 기간·장르에 맞는 플랫폼 순위 한 페이지를 수집하고 필요한 작품 번역을 채운다.
     * @param platformCode 순위를 제공하는 플랫폼
     * @param period 플랫폼별 집계 기간
     * @param genreId 외부 장르 식별자
     * @param page 요청할 페이지 번호
     * @return 원래 순위와 페이지 이동 정보를 보존한 응답. 작품 저장은 트랜잭션 완료 이후 처리한다.
     * @throws EntityNotFoundException 플랫폼 수집 전략을 찾을 수 없을 때
     */
    @Transactional
    @SneakyThrows
    public NovelRankingPageResponseDto list(PlatformCode platformCode, String period, String genreId, int page) {
        Platform platform = platformService.getPlatformByCode(platformCode);
        PlatformUrlTemplate urlTemplate = platformService.getUrlTemplate(platform.getId(), URL_TYPE);

        NovelRankingStrategy strategy =
                this.strategy(platformCode)
                        .orElseThrow(() -> new EntityNotFoundException("지원하지 않는 플랫폼입니다: " + platformCode));

        String url = strategy.getUrl(urlTemplate.getUrlPattern(), period, genreId, page);

        // 플랫폼 전략으로 순위를 수집한 뒤 확보한 작품 ID로 기존 번역을 조회한다.
        NovelRankingContext scrapped = strategy.scrape(url);
        List<NovelContext> scrappedRankings = scrapped.getNovelContexts();
        List<String> identifiers = scrappedRankings.stream().map(NovelContext::getIdentifier).toList();

        // 스크랩 한 데이터들 중 DB에 이미 존재하는 데이터 조회.
        // 순위에서 수집된 식별자만 조회해 원문과 저장된 번역을 작품별로 대조한다.
        List<Novel> existingNovels = novelService.findNovels(platform.getId(), identifiers);
        Map<String, Novel> existingNovelsMap = existingNovels.stream().collect(
                Collectors.toMap(Novel::getIdentifier, r -> r, (oldValue, newValue) -> oldValue));

        // 번역이 필요한 유닛들.
        List<TranslationUnit> dirtyUnits = new ArrayList<>();

        // 저장된 원문과 비교해 변경된 필드만 골라 루비와 번역을 새로 준비한다.
        for (NovelContext ctx : scrappedRankings) {
            Novel existing = existingNovelsMap.get(ctx.getIdentifier());

            // 번역 필요 데이터 수집.
            List<TranslationUnit> currentUnits =
                    Objects.isNull(existing) ? ctx.getAllUnit() : ctx.compareAndGetDirtyUnits(existing);

            // ja ruby 설정.
            currentUnits.forEach(unit -> unit.setJa(furiganaProcessor.convertToRuby(unit.getRawJa())));

            // 번역 대상에 추가.
            dirtyUnits.addAll(currentUnits);
        }

        // 모든 작품의 변경 분량을 모은 뒤 번역 서비스에 전달한다.
        if (!dirtyUnits.isEmpty()) {
            // Gemini 요청 - 한글 번역.
            this.translationExecutor.execute(dirtyUnits, AiRuleType.RANK, TranslationType.AI_SERVER);
        }

        // 현재 트랜잭션의 처리가 끝난 뒤 작품 저장을 넘기고, 응답은 수집한 순서 정보로 구성한다.
        catalogWrites.afterCompletion(() -> this.novelSafeSaver.saveNovels(platform, genreId, scrappedRankings));

        return NovelRankingPageResponseDto.of(scrapped.getPageNumberContext(), scrappedRankings);
    }
}
