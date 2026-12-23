package jp.co.translacat.domain.novel.search.novel.service;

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
import jp.co.translacat.domain.novel.search.novel.dto.NovelSearchPageResponseDto;
import jp.co.translacat.domain.novel.search.novel.model.NovelSearchContext;
import jp.co.translacat.domain.novel.translation.model.TranslationUnit;
import jp.co.translacat.infrastructure.client.ai.TranslationExecutor;
import jp.co.translacat.infrastructure.client.ai.common.TranslationType;
import jp.co.translacat.infrastructure.client.ai.server.AiRuleType;
import jp.co.translacat.infrastructure.japanese.FuriganaProcessor;
import jp.co.translacat.infrastructure.scraping.common.strategy.NovelSearchStrategy;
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
public class NovelSearchService {
    private final List<NovelSearchStrategy> strategies;

    private final PlatformUrlType URL_TYPE = PlatformUrlType.SEARCH;

    private final PlatformService platformService;
    private final NovelService novelService;

    private final NovelSafeSaver novelSafeSaver;

    private final TranslationExecutor translationExecutor;
    private final FuriganaProcessor furiganaProcessor;

    private Optional<NovelSearchStrategy> strategy(PlatformCode platformCode) {
        return strategies.stream().filter(s -> s.getPlatformCode() == platformCode).findFirst();
    }

    /**
     * 검색어로 플랫폼 작품 목록을 조회하고 기존 번역을 재사용해 검색 페이지를 구성한다.
     * @param platformCode 작품 검색을 담당하는 플랫폼
     * @param keyword 외부 검색에 사용할 문자열
     * @param page 요청할 페이지 번호
     * @return 검색 결과의 원래 순서와 페이지 이동 정보를 담은 응답. 응답 조합 전에 작품 저장을 호출한다.
     * @throws EntityNotFoundException 플랫폼 수집 전략을 찾을 수 없을 때
     */
    @Transactional
    @SneakyThrows
    public NovelSearchPageResponseDto list(PlatformCode platformCode, String keyword, int page) {
        Platform platform = platformService.getPlatformByCode(platformCode);
        PlatformUrlTemplate urlTemplate = platformService.getUrlTemplate(platform.getId(), URL_TYPE);

        NovelSearchStrategy strategy =
                this.strategy(platformCode)
                        .orElseThrow(() -> new EntityNotFoundException("지원하지 않는 플랫폼입니다: " + platformCode));

        String url = strategy.getUrl(urlTemplate.getUrlPattern(), keyword, page);

        // 플랫폼 검색을 먼저 수행해 저장소에서 확인할 현재 페이지 작품을 정한다.
        NovelSearchContext scrapped = strategy.scrape(url);
        List<NovelContext> scrappedNovels = scrapped.getNovelContexts();
        List<String> identifiers = scrappedNovels.stream().map(NovelContext::getIdentifier).toList();

        // 스크랩 한 데이터들 중 DB에 이미 존재하는 데이터 조회.
        // 검색 결과의 작품만 저장소에서 조회한다. 같은 원문이 있으면 기존 언어별 값을 재사용할 수 있다.
        List<Novel> existingNovels = novelService.findNovels(platform.getId(), identifiers);
        Map<String, Novel> existingNovelsMap = existingNovels.stream().collect(
                Collectors.toMap(Novel::getIdentifier, r -> r, (oldValue, newValue) -> oldValue));

        // 번역이 필요한 유닛들.
        List<TranslationUnit> dirtyUnits = new ArrayList<>();

        // 작품별 원문을 대조해 새 표시와 번역이 필요한 단위만 모은다.
        for (NovelContext ctx : scrappedNovels) {
            Novel existing = existingNovelsMap.get(ctx.getIdentifier());

            // 번역 필요 데이터 수집.
            List<TranslationUnit> currentUnits =
                    Objects.isNull(existing) ? ctx.getAllUnit() : ctx.compareAndGetDirtyUnits(existing);

            // ja ruby 설정.
            currentUnits.forEach(unit -> unit.setJa(furiganaProcessor.convertToRuby(unit.getRawJa())));

            // 번역 대상에 추가.
            dirtyUnits.addAll(currentUnits);
        }

        // 재사용할 수 없는 단위가 있을 때만 모아 번역 요청을 수행한다.
        if (!dirtyUnits.isEmpty()) {
            // Gemini 요청 - 한글 번역.
            this.translationExecutor.execute(dirtyUnits, AiRuleType.RANK, TranslationType.AI_SERVER);
        }

        // 언어별 값을 준비한 뒤 작품을 저장하고 수집한 페이지 정보를 사용해 응답을 구성한다.
        this.novelSafeSaver.saveNovels(platform, scrappedNovels);

        return NovelSearchPageResponseDto.of(scrapped.getPageNumberContext(), scrappedNovels);
    }
}
