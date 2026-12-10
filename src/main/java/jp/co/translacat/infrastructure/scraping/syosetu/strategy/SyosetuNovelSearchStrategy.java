package jp.co.translacat.infrastructure.scraping.syosetu.strategy;

import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.novel.search.novel.model.NovelSearchContext;
import jp.co.translacat.infrastructure.client.legacy.LegacyApiClientFacade;
import jp.co.translacat.infrastructure.scraping.common.strategy.NovelSearchStrategy;
import jp.co.translacat.infrastructure.scraping.syosetu.parser.SyosetuParser;
import lombok.RequiredArgsConstructor;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.stereotype.Component;

import java.util.stream.Stream;

@Component
@RequiredArgsConstructor
public class SyosetuNovelSearchStrategy implements NovelSearchStrategy {
    private final LegacyApiClientFacade legacyApiClientFacade;
    private final SyosetuParser syosetuParser;

    @Override
    public PlatformCode getPlatformCode() {
        return PlatformCode.SYOSETU;
    }

    @Override
    public String getUrl(String pattern, Object... urlArgs) {
        urlArgs = Stream.of(urlArgs)
                          .map(obj -> obj instanceof String ? ((String) obj).toLowerCase() : obj)
                          .toArray(Object[] ::new);
        return String.format(pattern, urlArgs);
    }

    /**
     * 지정한 소설가가 되자 검색 페이지에서 원문 결과와 페이지 이동 정보를 반환한다.
     */
    @Override
    public NovelSearchContext scrape(String url) {
        String response = this.legacyApiClientFacade.get(url, String.class);

        // HTML 수집이 끝난 뒤 검색 화면 전용 파서에 전달한다.
        Document document = Jsoup.parse(response);

        return this.syosetuParser.parseNovelSearch(document);
    }
}
