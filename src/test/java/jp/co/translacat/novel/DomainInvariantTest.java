package jp.co.translacat.novel;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.novel.application.NovelAudioService;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.NovelProblem;
import jp.co.translacat.novel.domain.SentenceSegmenter;
import jp.co.translacat.novel.domain.SourceEpisode;
import jp.co.translacat.novel.domain.TranslationPolicy;
import jp.co.translacat.novel.infrastructure.ai.StrictTranslationValidator;
import jp.co.translacat.novel.infrastructure.source.SyosyetuSourceAdapter;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.*;

class DomainInvariantTest {
    private final EpisodeKey key = new EpisodeKey("syosyetu", "n123aa", "1");
    private final SentenceSegmenter segmenter = new SentenceSegmenter();
    private final ObjectMapper json = new ObjectMapper();

    // 원문 분절은 인용, 공백과 빈 문단을 보존하고 같은 텍스트가 반복돼도 위치별 ID를 유지한다.
    @Test
    void reconstructionPreservesQuotesWhitespaceEmptyParagraphsAndDuplicatePositions() {
        // 준비
        List<String> paragraphs =
                List.of("「本当！？」「本当！？」\n　彼は3.14を見た……。", "", "同じ。 同じ。", "x😀".repeat(900));

        // 실행
        SourceEpisode source = segmenter.segment(key, "題", paragraphs, null, "2");
        SourceEpisode repeated = segmenter.segment(key, "題", paragraphs, null, "2");

        // 검증
        assertThat(source).isEqualTo(repeated);
        assertThat(source.segments()).extracting(SourceEpisode.Segment::id).doesNotHaveDuplicates();

        // 동일한 재분절 결과와 고유 ID를 확인한 뒤 문단별로 재결합해 정확한 원문과 비교한다.
        for (int p = 0; p < paragraphs.size(); p++) {
            int index = p;
            String reassembled = source.segments()
                                         .stream()
                                         .filter(s -> s.paragraphIndex() == index)
                                         .map(SourceEpisode.Segment::rawJa)
                                         .collect(Collectors.joining());
            assertThat(reassembled).isEqualTo(paragraphs.get(p));
        }
        assertThat(source.segments()).allSatisfy(segment -> {
            assertThat(segment.rawJa()).isEqualTo(segment.plainJa());
            if (!segment.rawJa().isEmpty()) {
                assertThat(Character.isHighSurrogate(segment.rawJa().charAt(segment.rawJa().length() - 1))).isFalse();
            }
        });
    }

    // 원문 문단 경계, 모델·계정의 변경으로 캐시 키가 분리되고 지원하지 않는 작품 키는 입력에서 거부된다.
    @Test
    void revisionAndCacheIdentityIncludePositionScopeModelAndSource() {
        // 준비
        SourceEpisode first = segmenter.segment(key, "題", List.of("ab", "c"), null, null);
        SourceEpisode edited = segmenter.segment(key, "題", List.of("a", "bc"), null, null);
        // 같은 문자들이 다른 문단에 배치된 원문으로 버전 차이를 확인한 뒤 모델과 계정 범위를 바꿔 검증한다.
        TranslationPolicy policy = new TranslationPolicy();

        // 실행 및 검증
        assertThat(first.revision()).isNotEqualTo(edited.revision());
        assertThat(policy.cacheKey(key, first, 1, "model-a"))
                .isNotEqualTo(policy.cacheKey(key, first, 2, "model-a"))
                .isNotEqualTo(policy.cacheKey(key, first, 1, "model-b"))
                .isNotEqualTo(policy.cacheKey(key, edited, 1, "model-a"));
        assertThatThrownBy(() -> new EpisodeKey("syosyetu", "../../localhost", "1")).isInstanceOf(NovelProblem.class);
        assertThatThrownBy(() -> new EpisodeKey("unsupported", "n123aa", "1")).hasMessage("PLATFORM_NOT_SUPPORTED");
        assertThatThrownBy(() -> new EpisodeKey("kakuyomu", "n123aa", "1")).hasMessage("EPISODE_ID_INVALID");
    }

    // 검증기가 응답 순서와 독립적으로 결과를 대응시키며 원래 구두점을 보존하고 잘못된 집합을 모두 거부한다.
    @Test
    void strictOutputMapsReversedIdsAndRejectsEveryMalformedSetWithoutEditingQuotes() throws Exception {
        // 준비
        List<SourceEpisode.Segment> units = segmenter.segment(key, "", List.of("一。二。"), null, null).segments();
        String first = units.getFirst().id();
        String second = units.getLast().id();
        StrictTranslationValidator validator = new StrictTranslationValidator();
        var valid = json.valueToTree(
                Map.of("items", List.of(Map.of("id", second, "text", "\"둘\""), Map.of("id", first, "text", "ABC"))));

        // 실행 및 검증
        assertThat(validator.validate(valid, units)).containsEntry(second, "\"둘\"").containsEntry(first, "ABC");

        // 정상 역순 응답을 먼저 검증하고 다른 ID, 타입, 누락·중복 구성이 들어올 때의 거부를 비교한다.
        List<Object> malformed = List.of(Map.of("items", List.of(Map.of("id", first, "text", "하나"))),
                Map.of("items", List.of(Map.of("id", first, "text", "하나"), Map.of("id", first, "text", "둘"))),
                Map.of("items", List.of(Map.of("id", first, "text", "하나"), Map.of("id", "extra", "text", "둘"))),
                Map.of("items", List.of(Map.of("id", first, "text", 2), Map.of("id", second, "text", "둘"))),
                Map.of("items", List.of(Map.of("id", first, "text", "  "), Map.of("id", second, "text", "둘"))),
                Map.of("items", valid.get("items"), "extra", true));
        for (Object bad : malformed) {
            assertThatThrownBy(() -> validator.validate(json.valueToTree(bad), units))
                    .hasMessage("TRANSLATION_SCHEMA_INVALID");
        }
        assertThatThrownBy(() -> validator.validate(json.readTree("{\"items\":null}"), units))
                .isInstanceOf(NovelProblem.class);
    }

    // 공개 회차 파싱은 서문과 후기를 제외하고 읽기와 본문을 분리하며 허용하지 않는 이동 링크는 비워 둔다.
    @Test
    void parserExcludesNotesRemovesRubyReadingsAndNeverExecutesOrFollowsUntrustedHtml() {
        // 준비
        String html = "<h1 class='p-novel__title'>題</h1><div class='js-novel-text'>"
                + "<p id='Lp1'>前書き</p><p id='L1'><ruby>猫<rt>ねこ</rt><rp>(</rp></ruby>。<br>"
                + "&lt;script&gt;literal&lt;/script&gt;<script>bad()</script></p><p id='L2'></p><p id='La1'>後書き</p></div>"
                + "<a class='c-pager__item--next' href='http://127.0.0.1/secret'>次</a>";

        // 고정 HTML을 분절까지 변환한 뒤 원래 평문과 읽기 위치, 이동값을 각각 확인한다.
        SourceEpisode parsed = new SyosyetuSourceAdapter().parse(key, html);

        // 검증
        assertThat(parsed.segments().stream().map(SourceEpisode.Segment::plainJa).collect(Collectors.joining()))
                .isEqualTo("猫。\n<script>literal</script>");
        assertThat(parsed.nextEpisodeId()).isNull();
        assertThat(parsed.segments()).anyMatch(s -> s.plainJa().isEmpty());
        assertThat(parsed.segments().getFirst().rubyTokens())
                .containsExactly(new SourceEpisode.RubyToken(0, 1, "猫", "ねこ"));
    }

    // 음성 바이트 한도는 원문 복원을 보존하고 번역 배치는 여러 조각을 한 호출에 묶을 수 있다.
    @Test
    void speechPartsPreserveEverythingWithinUtf8LimitAndTranslationChunksBatchMultipleSentences() {
        // 준비
        String text = "猫😀는 3.14를 보았다。".repeat(250);
        SourceEpisode source = segmenter.segment(key, "", List.of("猫。犬。鳥。"), null, null);

        // 실행
        List<String> parts = NovelAudioService.speechParts(text);
        var chunks = new TranslationPolicy().chunks(source.segments());

        // 검증
        assertThat(String.join("", parts)).isEqualTo(text);
        assertThat(parts).allSatisfy(
                part -> assertThat(part.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(1200));
        assertThat(chunks).hasSize(1);
        assertThat(chunks.getFirst()).hasSize(3);

        // 정상 음성 분리와 번역 묶음을 비교한 뒤 별도로 원문 크기 제한도 검증한다.
        assertThatThrownBy(() -> segmenter.segment(key, "", List.of("あ".repeat(100_001)), null, null))
                .hasMessage("SOURCE_SIZE_INVALID");
    }
}
