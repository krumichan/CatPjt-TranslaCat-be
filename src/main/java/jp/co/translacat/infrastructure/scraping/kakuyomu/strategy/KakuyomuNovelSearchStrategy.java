package jp.co.translacat.infrastructure.scraping.kakuyomu.strategy;

import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.novel.search.novel.model.NovelSearchContext;
import jp.co.translacat.infrastructure.scraping.common.strategy.NovelSearchStrategy;
import jp.co.translacat.infrastructure.client.legacy.LegacyApiClientFacade;
import jp.co.translacat.infrastructure.scraping.kakuyomu.KakuyomuUrls;
import jp.co.translacat.infrastructure.scraping.kakuyomu.parser.KakuyomuParser;
import lombok.RequiredArgsConstructor;
import org.jsoup.Jsoup;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

@Component
@RequiredArgsConstructor
public class KakuyomuNovelSearchStrategy implements NovelSearchStrategy {
    private final LegacyApiClientFacade legacyApiClientFacade;
    private final KakuyomuParser kakuyomuParser;

    @Override
    public PlatformCode getPlatformCode() {
        return PlatformCode.KAKUYOMU;
    }

    /**
     * 공개 검색 주소의 첫 인자를 UTF-8로 인코딩하고 결과 주소를 검증한다.
     * @param urlArgs 검색어를 첫 요소로 하는 입력. 원래 배열은 수정하지 않는다.
     */
    @Override
    public String getUrl(String pattern, Object... urlArgs) {
        Object[] args = urlArgs.clone();
        args[0] = URLEncoder.encode(String.valueOf(args[0]), StandardCharsets.UTF_8);

        // 인코딩을 마친 뒤 템플릿에 삽입해 검색어가 URL 구조를 바꾸지 않게 한다.
        return KakuyomuUrls.requirePublic(String.format(pattern, args)).toString();
    }

    /**
     * 공개 카쿠요무 검색 문서를 읽어서 결과와 페이지 이동 정보를 반환한다.
     */
    @Override
    public NovelSearchContext scrape(String url) {
        String sourceUrl = KakuyomuUrls.requirePublic(url).toString();

        // 허용된 주소로 요청한 다음 그 주소를 기준으로 응답 링크를 파싱한다.
        String response = legacyApiClientFacade.get(sourceUrl, String.class);
        return kakuyomuParser.parseNovelSearch(Jsoup.parse(response, sourceUrl));
    }
}
