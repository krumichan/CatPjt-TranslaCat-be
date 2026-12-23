package jp.co.translacat.novel.infrastructure.source;

import jp.co.translacat.novel.application.NovelPorts;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.NovelProblem;
import jp.co.translacat.novel.domain.SentenceSegmenter;
import jp.co.translacat.novel.domain.SourceEpisode;
import jp.co.translacat.novel.infrastructure.http.BoundedHttp;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Component
public class SyosyetuSourceAdapter implements NovelPorts.Source {
    private SentenceSegmenter segmenter = new SentenceSegmenter();
    @org.springframework.beans.factory.annotation.Autowired
    public void configureSegmentation(jp.co.translacat.novel.application.NovelExecutionSettings settings) {
        segmenter = settings.segmenter();
    }
    private static final int MAX_HTML_BYTES = 2_000_000;
    private final HttpClient client = HttpClient.newBuilder()
                                              .connectTimeout(Duration.ofSeconds(5))
                                              .followRedirects(HttpClient.Redirect.NEVER)
                                              .build();

    /**
     * 소설가가 되자의 공개 회차를 제한된 시간과 크기로 읽고 원문·읽기 표기·이동 정보를 반환한다.
     * @param key 사용할 공개 원문 주소의 작품·회차 식별자
     * @throws NovelProblem 공개 주소, HTTP 응답 혹은 본문 형식의 검증이 실패했을 때
     */
    @Override
    public SourceEpisode fetch(EpisodeKey key) {
        // 주소는 검증된 공개 식별자로만 구성한다. 외부 링크 및 redirect는 따라가지 않는다.
        URI uri = URI.create(key.sourceUrl());
        try {
            for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
                if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                        || address.isSiteLocalAddress() || address.isMulticastAddress()) {
                    throw new NovelProblem("SOURCE_ADDRESS_FORBIDDEN", 422);
                }
            }

            // 수집 주소를 확인한 뒤 전체 응답의 기한과 본문 크기가 제한된 요청을 보낸다.
            HttpRequest request = HttpRequest.newBuilder(uri)
                                          .timeout(Duration.ofSeconds(12))
                                          .header("User-Agent", "TranslaCat-Novel/1.0")
                                          .GET()
                                          .build();
            HttpResponse<byte[]> response = BoundedHttp.send(client, request, MAX_HTML_BYTES, 12_000);
            if (response.statusCode() != 200) {
                throw new NovelProblem(response.statusCode() == 404 ? "SOURCE_NOT_FOUND" : "SOURCE_UNAVAILABLE",
                        response.statusCode() == 404 ? 404 : 502);
            }
            return parse(key, new String(response.body(), StandardCharsets.UTF_8));
        } catch (NovelProblem problem) {
            throw problem;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new NovelProblem("SOURCE_INTERRUPTED", 503);
        } catch (Exception exception) {
            throw new NovelProblem("SOURCE_UNAVAILABLE", 502);
        }
    }

    /**
     * 소설가가 되자 본문 문서에서 회차 제목과 주 본문을 공통 분절 모델로 변환한다.
     * @return 원래 문서 순서의 본문과 읽기 목록을 갖는 원문 회차
     * @throws NovelProblem HTML 크기 또는 본문·제목 계약을 위반할 때
     */
    public SourceEpisode parse(EpisodeKey key, String html) {
        if (html == null || html.length() > MAX_HTML_BYTES) {
            throw new NovelProblem("SOURCE_TOO_LARGE", 413);
        }
        Document document = Jsoup.parse(html, key.sourceUrl());
        Element title = document.selectFirst(".p-novel__title, .novel_subtitle");
        List<String> paragraphs = new ArrayList<>();
        List<List<SourceEpisode.RubyToken>> ruby = new ArrayList<>();

        // 본문만 대상이다. ruby 발음은 제거하고 escaped '<...>' 일반 텍스트는 그대로 보존한다.
        for (Element paragraph : document.select(".js-novel-text p, #novel_honbun p")) {
            if (paragraph.id().startsWith("Lp") || paragraph.id().startsWith("La")
                    || paragraph.parents().stream().anyMatch(parent
                            -> parent.hasClass("p-novel__text--preface")
                                    || parent.hasClass("p-novel__text--afterword"))) {
                continue;
            }
            StringBuilder text = new StringBuilder();
            List<SourceEpisode.RubyToken> tokens = new ArrayList<>();
            paragraph.childNodes().forEach(node -> appendText(node, text, tokens));
            paragraphs.add(text.toString());
            ruby.add(tokens);
        }

        // 문단·읽기 좌표를 모두 정리하고 제목이 있는지 확인한 다음 같은 작품의 페이지 이동과 결합한다.
        if (title == null || paragraphs.isEmpty()) {
            throw new NovelProblem("SOURCE_PAGE_NOT_SUPPORTED", 422);
        }
        return segmenter.segment(key, title.text(), paragraphs,
                pagerId(key, document.selectFirst(".c-pager__item--before")),
                pagerId(key, document.selectFirst(".c-pager__item--next")), ruby);
    }

    // 문서 노드의 평문을 누적한다. 별도로 분리한 읽기는 현재 평문의 UTF-16 위치에 연결한다.
    private void appendText(org.jsoup.nodes.Node node, StringBuilder text, List<SourceEpisode.RubyToken> tokens) {
        if (node instanceof org.jsoup.nodes.TextNode value) {
            text.append(value.getWholeText());
            return;
        }

        // 평문을 먼저 복사하고 이후 처리할 요소를 본문 개행과 읽기 표기에 필요한 영역으로 제한한다.
        if (!(node instanceof Element element)
                || List.of("rt", "rp", "script", "style", "iframe", "object").contains(element.tagName())) {
            return;
        }
        if (element.tagName().equals("br")) {
            text.append('\n');
            return;
        }
        if (element.tagName().equals("ruby")) {
            Element base = element.clone();
            String reading =
                    base.select("rt").stream().map(Element::text).collect(java.util.stream.Collectors.joining());
            base.select("rt,rp,script,style,iframe,object").remove();
            String value = base.wholeText();
            // 원문 표면형을 붙이기 전 위치를 잡아 읽기 문자열과 같은 원문 범위를 저장한다.
            int start = text.length();
            text.append(value);
            if (!value.isEmpty() && !reading.isBlank()) {
                tokens.add(new SourceEpisode.RubyToken(start, text.length(), value, reading));
            }
            return;
        }
        element.childNodes().forEach(child -> appendText(child, text, tokens));
    }

    // 이동 링크가 요청한 같은 공개 작품의 회차를 가리키면 ID를 반환한다. 누락되거나 범위를 벗어나면 null이다.
    private String pagerId(EpisodeKey key, Element link) {
        if (link == null) {
            return null;
        }
        try {
            URI uri = URI.create(key.sourceUrl()).resolve(link.attr("href"));
            if (!"https".equals(uri.getScheme()) || !"ncode.syosetu.com".equals(uri.getHost()) || uri.getPort() != -1
                    || uri.getRawQuery() != null || uri.getUserInfo() != null) {
                return null;
            }
            // 공개 origin을 먼저 확인한 뒤 현재 작품의 경로와 숫자형 회차 ID를 대조한다.
            String prefix = "/" + key.novel() + "/";
            if (!uri.getPath().matches(java.util.regex.Pattern.quote(prefix) + "[1-9][0-9]{0,7}/?")) {
                return null;
            }
            return uri.getPath().substring(prefix.length()).replace("/", "");
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }
}
