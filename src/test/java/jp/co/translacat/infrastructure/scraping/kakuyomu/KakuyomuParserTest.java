package jp.co.translacat.infrastructure.scraping.kakuyomu;

import jp.co.translacat.infrastructure.scraping.kakuyomu.parser.KakuyomuParser;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.SentenceSegmenter;
import jp.co.translacat.novel.domain.SourceEpisode;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KakuyomuParserTest {
    private static final String WORK = "11054822662896759076";
    private static final String EPISODE = "11054822662896857470";
    private final KakuyomuParser parser = new KakuyomuParser();

    // 공개 순위 연결의 작품 순서를 유지하고 문자열 식별자, 순위, 소개와 다음 링크를 그대로 반환해야 한다.
    @Test
    void currentRankingUsesPublicConnectionOrderFullIntroductionAndOriginalRanks() throws Exception {
        // 준비: 실제 공개 Apollo 구조와 작품·작가 ID를 줄인 fixture를 읽는다.
        var document = fixture("ranking", "https://kakuyomu.jp/rankings/all/daily?work_variation=long");

        // 실행: 리뷰·광고 추천 목록을 제외한 공개 랭킹 connection을 변환한다.
        var result = parser.parseNovelRanking(document);

        // 검증: 20자리 문자열 ID, 실제 순위와 생략하지 않은 소개가 보존된다.
        assertThat(result.getNovelContexts()).hasSize(2);
        assertThat(result.getNovelContexts())
                .extracting(item -> item.getIdentifier())
                .containsExactly(WORK, "11054822663257725157");
        assertThat(result.getNovelContexts()).extracting(item -> item.getRank()).containsExactly(1, 2);
        assertThat(result.getNovelContexts().getFirst().getAuthorIdentifier()).isEqualTo("K_Mizukagami");
        assertThat(result.getNovelContexts().getFirst().getGenreText()).isEqualTo("現代ファンタジー");
        assertThat(result.getNovelContexts().getFirst().getSynopsis().getRawJa())
                .isEqualTo("紹介の一行目。\n省略されていない最後の一行。");
        assertThat(result.getPageNumberContext().getNext()).isEqualTo(2);

        // 카드의 순위와 표시 정보를 확인한 뒤 현재 조건으로 이어지는 실제 탐색 링크를 대조한다.
        assertThat(parser.validatedNextPage(document, document.baseUri()))
                .isEqualTo("https://kakuyomu.jp/rankings/all/daily?work_variation=long&page=2");
    }

    // 검색 연결의 작품만 순서대로 읽고 전체 소개와 검색 페이지 정보를 유지하는지 확인한다.
    @Test
    void currentSearchUsesItsOwnNodesAndKeepsFullIntroduction() throws Exception {
        // 준비
        var document = fixture("search", "https://kakuyomu.jp/search?q=%E7%8C%AB");

        // 같은 브라우저 문서 안의 다른 목록과 섞이지 않도록 검색 파서의 결과만 확인한다.
        var result = parser.parseNovelSearch(document);

        // 검증: 검색 순서와 공개 총 페이지 정보가 랭킹/추천 작품과 섞이지 않는다.
        assertThat(result.getNovelContexts()).hasSize(2);
        assertThat(result.getNovelContexts().getFirst().getIdentifier()).isEqualTo("16817330667934624350");
        assertThat(result.getNovelContexts().getFirst().getAuthorIdentifier()).isEqualTo("tamamossan");
        assertThat(result.getNovelContexts().getFirst().getSynopsis().getRawJa()).endsWith("最後の一行。");
        assertThat(result.getPageNumberContext().getCurrent()).isEqualTo(1);
        assertThat(result.getPageNumberContext().getNext()).isEqualTo(2);
        assertThat(result.getPageNumberContext().getLast()).isEqualTo(759);
    }

    // 공개 상세 문서에서 전체 목차와 긴 작품·회차 ID, 가려지지 않은 소개를 보존한다.
    @Test
    void detailReadsFullPublicTocWithoutParsingLongIdentifiersAsNumbers() throws Exception {
        // 준비: DOM의 소개는 축약됐지만 공개 초기 상태에는 전체 소개와 목차가 있다.
        var document = fixture("work", KakuyomuUrls.workUrl(WORK));

        // 요청한 작품 ID를 파서에 넘긴 뒤 전체 공개 목차가 올바른 순번으로 연결되는지 확인한다.
        var result = parser.parseNovelDetail(document, WORK);

        // 검증: String ID를 유지하고 제목·작가·목차의 원래 순서를 보존한다.
        assertThat(result.getNovelContext().getIdentifier()).isEqualTo(WORK);
        assertThat(result.getNovelContext().getTitle().getRawJa()).startsWith("それでも世界は回っている");
        assertThat(result.getNovelContext().getSynopsis().getRawJa())
                .isEqualTo("最初の紹介文。\n最後まで省略しない紹介文。");
        assertThat(result.getRawEpisodeContexts())
                .extracting(item -> item.getIdentifier())
                .containsExactly(EPISODE, "11054822662897184936", "11054822662897352510");
        assertThat(result.getRawEpisodeContexts()).extracting(item -> item.getSequence()).containsExactly(1, 2, 3);
        assertThat(result.getRawEpisodeContexts().getFirst().getTitle().getRawJa()).isEqualTo("序章 第1話 奥地にて");
    }

    // 원문 변환 후 읽기 위치, 문단·빈 줄과 같은 작품의 이전·다음 회차를 유지해야 한다.
    @Test
    void sourceEpisodePreservesRubyOffsetsParagraphsBlankLinesAndNavigation() throws Exception {
        // 준비
        var document = fixture("episode", KakuyomuUrls.episodeUrl(WORK, EPISODE));
        var key = new EpisodeKey("kakuyomu", WORK, EPISODE);

        // 실행
        SourceEpisode source = parser.parseSourceEpisode(document, key, new SentenceSegmenter());
        var paragraphs = source.segments().stream().collect(Collectors.groupingBy(SourceEpisode.Segment::paragraphIndex,
                java.util.TreeMap::new, Collectors.mapping(SourceEpisode.Segment::plainJa, Collectors.joining())));

        // 검증: 읽기 발음은 원문과 분리되고 본문 밖 광고·실행 코드는 원문으로 섞이지 않는다.
        assertThat(paragraphs.values())
                .containsExactly("　山田は猫を見た。", "\n", "「明日も来る？」\n彼女は尋ねた。", "<合図>を待つ。");
        assertThat(source.segments().getFirst().rubyTokens())
                .containsExactly(new SourceEpisode.RubyToken(1, 3, "山田", "やまだ"));
        assertThat(source.segments().stream().flatMap(segment -> segment.rubyTokens().stream()))
                .anySatisfy(token -> assertThat(token).isEqualTo(new SourceEpisode.RubyToken(1, 3, "明日", "あした")));
        assertThat(source.prevEpisodeId()).isEqualTo("11054822662896857469");
        assertThat(source.nextEpisodeId()).isEqualTo("11054822662897184936");
        assertThat(source.revision())
                .isEqualTo(parser.parseSourceEpisode(document, key, new SentenceSegmenter()).revision());

        // 동일 입력이 같은 원문 버전을 갖는지 확인한 다음 읽기만 바꿔 버전이 달라지는지 대조한다.
        document.selectFirst("rt").text("やまた");
        assertThat(source.revision())
                .isNotEqualTo(parser.parseSourceEpisode(document, key, new SentenceSegmenter()).revision());
    }

    // 기존 API용 회차에서도 평문과 안전한 읽기 표시를 함께 만들고 광고·실행 태그는 제외한다.
    @Test
    void legacyEpisodeKeepsSafeRubyMarkupAlongsidePlainText() throws Exception {
        // 준비
        var document = fixture("episode", KakuyomuUrls.episodeUrl(WORK, EPISODE));

        // 일반 원문 추출과 달리 표시용 HTML까지 만드는 기존 회차 진입점으로 실행한다.
        var result = parser.parseEpisode(document, WORK, EPISODE);

        // 검증: 기존 에피소드 계약도 문단을 유지하고 script·iframe은 노출하지 않는다.
        assertThat(result.getEpisodeContentContexts()).hasSize(4);
        var first = result.getEpisodeContentContexts().getFirst().getContent();
        assertThat(first.getRawJa()).isEqualTo("　山田は猫を見た。");
        assertThat(first.getJa()).contains("<ruby>", "<rt>やまだ</rt>");
        assertThat(result.getEpisodeContentContexts().getLast().getContent().getJa())
                .doesNotContain("script", "iframe", "paidTts", "危険な広告");
        assertThat(result.getEpisodePagerContext().getListIdentifier()).isEqualTo(WORK);
    }

    // 이전·다음 링크의 목적지가 같은 공개 작품 범위를 벗어나면 이동 정보를 비워 둔다.
    @Test
    void navigationNeverUsesExternalHostOrAnotherWork() throws Exception {
        // 준비: 외부 입력으로 들어온 pager의 host와 작품 경로를 바꾼다.
        var document = fixture("episode", KakuyomuUrls.episodeUrl(WORK, EPISODE));
        document.selectFirst("link[rel=prev]").attr("href", "https://example.com/works/" + WORK + "/episodes/9");
        document.selectFirst("link[rel=next]").attr("href", "https://kakuyomu.jp/works/99/episodes/8");
        document.select("#contentMain-readNextEpisode").remove();

        // 실행
        var source =
                parser.parseSourceEpisode(document, new EpisodeKey("kakuyomu", WORK, EPISODE), new SentenceSegmenter());

        // 변경한 링크가 두 이동 방향 모두에 적용되지 않았는지 검증한다.
        assertThat(source.prevEpisodeId()).isNull();
        assertThat(source.nextEpisodeId()).isNull();
    }

    // 작품·회차가 다른 문서나 접근 제한 문서는 원문 본문으로 받아들이면 안 된다.
    @Test
    void mismatchedCanonicalAndRestrictedReaderCannotBecomeSource() throws Exception {
        // 준비
        var document = fixture("episode", KakuyomuUrls.episodeUrl(WORK, EPISODE));
        document.selectFirst("link[rel=canonical]").attr("href", "https://kakuyomu.jp/works/999/episodes/1");

        // 실행·검증: 잘못 전달된 회차와 접근 제한 페이지를 정상 빈 본문으로 저장하지 않는다.
        assertThatThrownBy(()
                                   -> parser.parseSourceEpisode(document, new EpisodeKey("kakuyomu", WORK, EPISODE),
                                           new SentenceSegmenter()))
                .hasMessage("SOURCE_PAGE_NOT_SUPPORTED");

        // 대표 주소 불일치에 이어 본문을 제공하지 않는 공개 접근 제한 문서도 별도로 검사한다.
        var restricted = Jsoup.parse("<h1>ログインして続きを読む</h1>", KakuyomuUrls.episodeUrl(WORK, EPISODE));
        assertThatThrownBy(()
                                   -> parser.parseSourceEpisode(restricted, new EpisodeKey("kakuyomu", WORK, EPISODE),
                                           new SentenceSegmenter()))
                .hasMessage("SOURCE_PAGE_NOT_SUPPORTED");
    }

    @Test
    void malformedInitialStateIsNotReportedAsSuccessfulEmptyCatalog() {
        // 준비
        var document = Jsoup.parse("<script id=__NEXT_DATA__>{bad json</script>", "https://kakuyomu.jp/search?q=x");

        // 실행·검증
        assertThatThrownBy(() -> parser.parseNovelSearch(document)).hasMessage("SOURCE_PAGE_NOT_SUPPORTED");
    }

    // 공개 구조의 검색 결과가 명시적으로 비어 있는 경우 추천 링크를 검색 결과로 가져오지 않는다.
    @Test
    void validEmptySearchDoesNotImportRecommendedWorks() {
        // 준비: 검색 connection이 빈 것이며 다른 작품 카드가 있어도 검색 결과는 아니다.
        String html = "<h3><a href='/works/123'>おすすめ</a></h3><script id=__NEXT_DATA__>"
                + "{\"props\":{\"pageProps\":{\"__APOLLO_STATE__\":{\"ROOT_QUERY\":{\"searchWorks({})\":{\"nodes\":[],\"totalCount\":0}}}}}}</script>";

        // 동일한 HTML에 정상 빈 검색과 일반 작품 링크를 함께 둔 상태로 검색 파서를 실행한다.
        var result = parser.parseNovelSearch(Jsoup.parse(html, "https://kakuyomu.jp/search?q=none"));

        // 검증
        assertThat(result.getNovelContexts()).isEmpty();
    }

    // 구형 HTML 카드로 대체 파싱할 때에도 작품·작가 식별자와 표시용 루비, 실제 순위가 유지된다.
    @Test
    void oldPublicCardFallbackPreservesTitleReadingAndOriginalRank() {
        // 준비: 공개 초기 상태가 없는 이전 HTML 구조를 사용한다.
        String html = "<div class=widget-workCard><span class=widget-workCard-rankLabel>15</span>"
                + "<h3 class=widget-workCard-title><a href='/works/11054822662896759076'><ruby>猫<rt>ねこ</rt></ruby>の話</a></h3>"
                + "<a href='/users/author-name'>作者</a><div class=widget-workCard-introduction>紹介の本文</div><p>完結済</p></div>";

        // 실행
        var result = parser.parseNovelRanking(Jsoup.parse(html, "https://kakuyomu.jp/rankings/all/entire"));

        // 구조화 데이터가 없는 입력에서 찾아낸 카드 하나의 원래 값과 표시값을 함께 비교한다.
        assertThat(result.getNovelContexts()).singleElement().satisfies(item -> {
            assertThat(item.getIdentifier()).isEqualTo(WORK);
            assertThat(item.getRank()).isEqualTo(15);
            assertThat(item.getTitle().getRawJa()).isEqualTo("猫の話");
            assertThat(item.getTitle().getJa()).contains("<rt>ねこ</rt>");
            assertThat(item.getAuthorIdentifier()).isEqualTo("author-name");
        });
    }

    // 명시 순위가 없는 이전 카드 형식도 두 번째 원문 페이지에서 앞 페이지의 길이를 순위에 반영한다.
    @Test
    void oldPublicCardsWithoutRankLabelsKeepSecondPageRankOffset() {
        // 준비: 원격 두 번째 페이지의 이전 HTML에 명시 순위 label이 없는 상황이다.
        String html = "<div class=widget-workCard><h3 class=widget-workCard-title>"
                + "<a href='/works/11054822662896759076'>最初の作品</a></h3><div class=widget-workCard-introduction>紹介</div></div>"
                + "<div class=widget-workCard><h3 class=widget-workCard-title>"
                + "<a href='/works/11054822663257725157'>次の作品</a></h3><div class=widget-workCard-introduction>紹介</div></div>";

        // 명시 순위가 없는 두 카드를 두 번째 페이지 주소로 읽어 페이지 오프셋을 적용한다.
        var result = parser.parseNovelRanking(Jsoup.parse(html, "https://kakuyomu.jp/rankings/all/entire?page=2"));

        // 검증: 화면 도착 번호로 바꾸거나 원격 페이지마다 1위로 다시 시작하지 않는다.
        assertThat(result.getNovelContexts()).extracting(item -> item.getRank()).containsExactly(101, 102);
    }

    // 공개 URL의 긴 식별자가 문자열로 유지되고 허용 주소 계약을 위반한 후보는 거부되는지 확인한다.
    @Test
    void publicUrlsKeepLongIdsAndRejectHostPathAndPagingEscapes() {
        // 준비·실행·검증: 정수 범위를 넘는 ID는 그대로 유지하고 외부 경로를 허용하지 않는다.
        String longest = "12345678901234567890123456789012";
        assertThat(KakuyomuUrls.workId(KakuyomuUrls.episodeUrl(longest, EPISODE))).isEqualTo(longest);
        assertThat(KakuyomuUrls.episodeId(KakuyomuUrls.episodeUrl(WORK, EPISODE), WORK)).isEqualTo(EPISODE);

        // 정상 식별자 왕복을 확인한 뒤 허용 origin·경로·페이지의 조건을 독립적으로 검사한다.
        for (String bad : List.of("http://kakuyomu.jp/works/1", "https://example.com/works/1",
                     "https://kakuyomu.jp.evil.test/works/1", "https://user@kakuyomu.jp/works/1",
                     "https://kakuyomu.jp:443/works/1", "https://kakuyomu.jp/works/%31", "https://kakuyomu.jp/works/0",
                     "https://kakuyomu.jp/works/0001", "https://kakuyomu.jp/works/1/../../admin",
                     "https://kakuyomu.jp/rankings/all/quarter", "https://kakuyomu.jp/search?page=0",
                     "https://kakuyomu.jp/search?page=1&page=2")) {
            assertThatThrownBy(() -> KakuyomuUrls.requirePublic(bad)).hasMessage("KAKUYOMU_URL_INVALID");
        }
    }

    // 정확히 한 페이지 뒤이며 기존 origin과 목록 선택 조건이 같은 링크만 페이지 이동에 사용한다.
    @Test
    void nextPageMustKeepHostPathQueryAndExactNextNumber() {
        // 준비
        String current = "https://kakuyomu.jp/search?q=%E7%8C%AB&page=1";

        // 실행·검증
        assertThat(KakuyomuUrls.pagination(current, "/search?q=%E7%8C%AB&page=2"))
                .contains("https://kakuyomu.jp/search?q=%E7%8C%AB&page=2");

        // 정상 다음 링크를 통과시킨 뒤 주소·검색어·페이지 조건이 달라진 입력은 각각 거부되는지 확인한다.
        for (String bad : List.of("https://example.com/search?q=%E7%8C%AB&page=2", "/search?q=dog&page=2",
                     "/search?q=%E7%8C%AB&page=3", "/works/1?page=2", "//example.com/search?q=%E7%8C%AB&page=2")) {
            assertThat(KakuyomuUrls.pagination(current, bad)).isEmpty();
        }
    }

    private Document fixture(String kind, String url) throws Exception {
        String html =
                new ClassPathResource("kakuyomu/current-" + kind + ".html").getContentAsString(StandardCharsets.UTF_8);
        return Jsoup.parse(html, url);
    }
}
