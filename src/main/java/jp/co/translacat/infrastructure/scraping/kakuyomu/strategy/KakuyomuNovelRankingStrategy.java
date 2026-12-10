package jp.co.translacat.infrastructure.scraping.kakuyomu.strategy;

import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.common.enums.RankingPeriod;
import jp.co.translacat.domain.novel.ranking.novel.dto.NovelRankingPeriodResponseDto;
import jp.co.translacat.domain.novel.ranking.novel.model.NovelRankingContext;
import jp.co.translacat.infrastructure.client.legacy.LegacyApiClientFacade;
import jp.co.translacat.infrastructure.scraping.common.strategy.NovelRankingStrategy;
import jp.co.translacat.infrastructure.scraping.kakuyomu.enums.KakuyomuRankingPeriod;
import jp.co.translacat.infrastructure.scraping.kakuyomu.KakuyomuUrls;
import jp.co.translacat.infrastructure.scraping.kakuyomu.parser.KakuyomuParser;
import lombok.RequiredArgsConstructor;
import org.jsoup.Jsoup;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Stream;

@Component
@RequiredArgsConstructor
public class KakuyomuNovelRankingStrategy implements NovelRankingStrategy {
    private final LegacyApiClientFacade legacyApiClientFacade;
    private final KakuyomuParser kakuyomuParser;

    @Override
    public PlatformCode getPlatformCode() {
        return PlatformCode.KAKUYOMU;
    }

    @Override
    public List<NovelRankingPeriodResponseDto> getPeriods() {
        return Stream.of(KakuyomuRankingPeriod.values()).map(RankingPeriod::toResponseDto).toList();
    }

    /**
     * 카쿠요무 순위 주소에 집계 기간을 변환해 적용한다.
     * @param pattern 공개 순위 페이지 URL 템플릿
     * @param urlArgs 기간을 첫 요소로 하는 템플릿 입력
     * @return 검증된 공개 순위 주소. 인자 배열은 변경하지 않는다.
     */
    @Override
    public String getUrl(String pattern, Object... urlArgs) {
        Object[] args = urlArgs.clone();
        String period = String.valueOf(args[0]);
        args[0] = "entire".equalsIgnoreCase(period) ? "entire" : parsePeriod(period).getUrlParam();

        // 공개 기간을 플랫폼 표기로 바꾼 뒤 최종 주소를 검증한다.
        return KakuyomuUrls.requirePublic(String.format(pattern, args)).toString();
    }

    /**
     * 카쿠요무 순위 주소를 검증하고 원문 HTML의 작품 목록과 페이지 이동 정보를 읽는다.
     */
    @Override
    public NovelRankingContext scrape(String url) {
        String sourceUrl = KakuyomuUrls.requirePublic(url).toString();

        // 외부 요청은 허용된 공개 주소를 확인한 뒤 수행하고, 동일한 기준 주소에서 링크를 해석한다.
        String response = this.legacyApiClientFacade.get(sourceUrl, String.class);
        return kakuyomuParser.parseNovelRanking(Jsoup.parse(response, sourceUrl));
    }

    private RankingPeriod parsePeriod(String periodCode) {
        return Stream.of(KakuyomuRankingPeriod.values())
                .filter(p -> p.matches(periodCode))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("지원하지 않는 주기입니다: " + periodCode));
    }
}
