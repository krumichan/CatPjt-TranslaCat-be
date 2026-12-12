package jp.co.translacat.domain.novel.novel.facade;

import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.common.enums.PlatformUrlType;
import jp.co.translacat.domain.novel.episode.dto.EpisodeResponseDto;
import jp.co.translacat.domain.novel.episode.model.EpisodeDetailContext;
import jp.co.translacat.domain.novel.episode.service.EpisodeService;
import jp.co.translacat.domain.novel.novel.entity.Novel;
import jp.co.translacat.domain.novel.novel.model.NovelContext;
import jp.co.translacat.domain.novel.novel.service.NovelService;
import jp.co.translacat.domain.novel.platform.entity.Platform;
import jp.co.translacat.domain.novel.platform.entity.PlatformUrlTemplate;
import jp.co.translacat.domain.novel.platform.service.PlatformService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class NovelEpisodeFacade {
    private final PlatformService platformService;
    private final NovelService novelService;
    private final EpisodeService episodeService;

    /**
     * 플랫폼과 작품 식별자로 단편 URL을 읽어 번역된 회차 응답을 반환한다.
     * 응답을 만들기 전에 조회한 작품이 요청과 같은지 확인하고 작품 정보를 동기화한다.
     */
    @Transactional
    public EpisodeResponseDto getTranslatedEpisode(PlatformCode platformCode, String novelIdentifier) {
        // 플랫폼 정보를 읽은 뒤 단편의 URL 템플릿을 결정한다.
        Platform platform = platformService.getPlatformByCode(platformCode);
        PlatformUrlTemplate urlTemplate = platformService.getUrlTemplate(platform.getId(), PlatformUrlType.SHORT);

        // 원문에서 제목과 본문을 한 번에 읽어 이후 검증과 번역에 같은 결과를 넘긴다.
        EpisodeDetailContext scrappedEpisodeDetail =
                episodeService.scrapeEpisodeDetail(platformCode, urlTemplate.getUrlPattern(), novelIdentifier);

        return this.processTranslatedEpisode(platform, novelIdentifier, scrappedEpisodeDetail);
    }

    /**
     * 플랫폼·작품·회차 식별자로 연재 회차를 읽어 번역된 본문 응답을 반환한다.
     * 스크래핑과 작품 동기화에 성공한 경우에만 본문 처리로 넘어간다.
     */
    @Transactional
    public EpisodeResponseDto getTranslatedEpisode(
            PlatformCode platformCode, String novelIdentifier, String episodeId) {
        // 플랫폼 정보를 읽은 뒤 연재 회차의 URL 템플릿을 결정한다.
        Platform platform = platformService.getPlatformByCode(platformCode);
        PlatformUrlTemplate urlTemplate = platformService.getUrlTemplate(platform.getId(), PlatformUrlType.EPISODE);

        // 해당 회차의 원문을 읽어 작품 동기화와 본문 번역이 같은 스냅샷을 사용하게 한다.
        EpisodeDetailContext scrappedEpisodeDetail = episodeService.scrapeEpisodeDetail(
                platformCode, urlTemplate.getUrlPattern(), novelIdentifier, episodeId);

        return this.processTranslatedEpisode(platform, novelIdentifier, scrappedEpisodeDetail);
    }

    // 원문 식별자를 검사하고 작품을 DB에서 동기화한 뒤 회차 본문 처리로 연결한다.
    private EpisodeResponseDto processTranslatedEpisode(
            Platform platform, String novelIdentifier, EpisodeDetailContext scrappedEpisodeDetail) {
        // 외부에서 읽은 작품이 요청한 식별자와 같아야 저장 경로로 진행한다.
        NovelContext scrappedNovel = scrappedEpisodeDetail.getNovelDetailContext().getNovelContext();
        if (!novelIdentifier.equals(scrappedNovel.getIdentifier())) {
            throw new IllegalArgumentException(
                    "Novel Identifier is not matched: " + novelIdentifier + " vs " + scrappedNovel.getIdentifier());
        }

        // 회차가 연결될 작품 레코드를 먼저 확보하고 원문 메타데이터와 맞춘다.
        Novel maybeNovel = novelService.findNovel(platform.getId(), novelIdentifier).orElse(null);
        Novel existingNovel = novelService.saveAndGetNovel(platform, maybeNovel, scrappedNovel);

        // 작품 레코드에 연결해 기존 번역 재사용 또는 본문 번역·저장을 수행한다.
        return episodeService.processEpisodeTranslation(platform.getCode(), existingNovel, scrappedEpisodeDetail);
    }
}
