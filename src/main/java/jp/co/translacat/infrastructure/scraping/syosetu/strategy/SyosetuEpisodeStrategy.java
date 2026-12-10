package jp.co.translacat.infrastructure.scraping.syosetu.strategy;

import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.novel.episode.model.EpisodeContentContext;
import jp.co.translacat.domain.novel.episode.model.EpisodeDetailContext;
import jp.co.translacat.domain.novel.episode.model.EpisodePagerContext;
import jp.co.translacat.domain.novel.novel.model.NovelContext;
import jp.co.translacat.domain.novel.novel.model.NovelDetailContext;
import jp.co.translacat.domain.novel.novel.model.RawEpisodeContext;
import jp.co.translacat.global.utils.PathUtil;
import jp.co.translacat.infrastructure.client.legacy.LegacyApiClientFacade;
import jp.co.translacat.infrastructure.scraping.common.strategy.EpisodeStrategy;
import jp.co.translacat.infrastructure.scraping.syosetu.parser.SyosetuParser;
import lombok.RequiredArgsConstructor;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
public class SyosetuEpisodeStrategy implements EpisodeStrategy {
    private final LegacyApiClientFacade legacyApiClientFacade;
    private final SyosetuParser syosetuParser;

    @Override
    public PlatformCode getPlatformCode() {
        return PlatformCode.SYOSETU;
    }

    @Override
    public String getUrl(String pattern, Object[] urlArgs) {
        return String.format(pattern, urlArgs);
    }

    /**
     * 소설가가 되자 회차 페이지에서 본문·이동 정보와 연결된 작품 정보를 수집한다.
     */
    @Override
    public EpisodeDetailContext scrape(String url) {
        // 원문 HTML을 하나의 문서로 만들고 이후 추출 단계에서 같은 내용을 사용한다.
        String response = this.legacyApiClientFacade.get(url, String.class);
        Document document = Jsoup.parse(response);

        // 원문 회차 문서에서 먼저 이전·다음·목록의 이동 정보를 읽는다.
        EpisodePagerContext pager = this.syosetuParser.parseEpisodePager(document);

        // 문서의 작품 정보 링크가 있을 때 연결된 작품 상세를 조회한다.
        NovelContext novelContext = this.fetchNovelContextFromHeader(document);

        // 요청 경로에서 현재 회차 ID를 확인한 뒤 제목과 본문을 같은 회차 문맥에 담는다.
        String episodeId = this.syosetuParser.extractEpisodeId(PathUtil.extractPath(url));
        List<RawEpisodeContext> rawEpisodes = this.syosetuParser.parseCurrentEpisodeInfo(document, episodeId);
        List<EpisodeContentContext> contents = this.syosetuParser.parseEpisodeContents(document);

        return EpisodeDetailContext.builder()
                .episodePagerContext(pager)
                .novelDetailContext(
                        NovelDetailContext.builder().novelContext(novelContext).rawEpisodeContexts(rawEpisodes).build())
                .episodeContentContexts(contents)
                .build();
    }

    // 회차 헤더가 가리키는 작품 상세를 읽는다. 링크가 없으면 외부 요청 없이 null을 반환한다.
    private NovelContext fetchNovelContextFromHeader(Document document) {
        // 소설 작품 정보 URL 취득.
        String detailUrl = this.syosetuParser.extractNovelDetailUrlFromHeader(document);

        // URL이 없으면 API를 호출하지 않고 바로 null 반환
        if (detailUrl == null || detailUrl.isBlank()) {
            return null;
        }

        // 링크가 확인된 경우에만 작품 상세를 요청해 회차의 상위 메타데이터로 사용한다.
        String NovelDetailResponse = this.legacyApiClientFacade.get(detailUrl, String.class);
        Document detailDocument = Jsoup.parse(NovelDetailResponse);

        return this.syosetuParser.parseNovelDetail(detailDocument);
    }
}
