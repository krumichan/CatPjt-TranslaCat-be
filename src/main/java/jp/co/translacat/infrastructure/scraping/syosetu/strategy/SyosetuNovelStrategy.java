package jp.co.translacat.infrastructure.scraping.syosetu.strategy;

import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.common.model.PageNumberContext;
import jp.co.translacat.domain.novel.novel.model.NovelContext;
import jp.co.translacat.domain.novel.novel.model.NovelDetailContext;
import jp.co.translacat.domain.novel.novel.model.RawEpisodeContext;
import jp.co.translacat.infrastructure.client.legacy.LegacyApiClientFacade;
import jp.co.translacat.infrastructure.scraping.common.strategy.NovelStrategy;
import jp.co.translacat.infrastructure.scraping.syosetu.parser.SyosetuParser;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.stereotype.Component;

import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class SyosetuNovelStrategy implements NovelStrategy {
    private final LegacyApiClientFacade legacyApiClientFacade;
    private final SyosetuParser syosetuParser;

    @Override
    public PlatformCode getPlatformCode() {
        return PlatformCode.SYOSETU;
    }

    @Override
    public String getUrl(String pattern, Object... urlArgs) {
        return String.format(pattern, urlArgs);
    }

    /**
     * 소설가가 되자 작품 목차에서 원래의 회차 목록과 페이지 이동 정보, 작품 상세를 수집한다.
     */
    @SneakyThrows
    @Override
    public NovelDetailContext scrape(String url) {
        // 요청한 목차 한 페이지를 받아 이후 입력에서 같은 HTML을 사용한다.
        String response = this.legacyApiClientFacade.get(url, String.class);
        Document document = Jsoup.parse(response);

        // 현재 목차의 이동 정보를 파싱한 뒤 다른 페이지에 속한 값이 섞이지 않도록 같은 문서에서 회차를 읽는다.
        PageNumberContext pageNumberContext = this.syosetuParser.parseEpisodeListPageNumbers(document);

        // 목차 헤더에 연결된 작품 상세에서 제목·작가·소개를 가져온다.
        NovelContext novelContext = this.fetchNovelContextFromHeader(document);

        // 요청한 목차 페이지에 실제로 표시된 회차만 추출해 작품과 연결한다.
        List<RawEpisodeContext> rawEpisodeContexts = this.syosetuParser.extractEpisodes(document);

        return NovelDetailContext.builder()
                .pageNumberContext(pageNumberContext)
                .novelContext(novelContext)
                .rawEpisodeContexts(rawEpisodeContexts)
                .build();
    }

    // 목차 헤더가 가리키는 작품 상세를 조회한다. 링크가 없으면 null을 반환한다.
    private NovelContext fetchNovelContextFromHeader(Document document) {
        // 소설 작품 정보 URL 취득.
        String detailUrl = this.syosetuParser.extractNovelDetailUrlFromHeader(document);

        // URL이 없으면 API를 호출하지 않고 바로 null 반환
        if (detailUrl == null || detailUrl.isBlank()) {
            return null;
        }

        // 링크가 있을 때만 별도의 작품 페이지를 요청하고 해당 문서에서 상세를 읽는다.
        String NovelDetailResponse = this.legacyApiClientFacade.get(detailUrl, String.class);
        Document detailDocument = Jsoup.parse(NovelDetailResponse);

        return this.syosetuParser.parseNovelDetail(detailDocument);
    }
}
