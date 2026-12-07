package jp.co.translacat.novel;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.novel.domain.*;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import static org.assertj.core.api.Assertions.*;

class ContiguousContextTest {
    private final TranslationPlanner planner = new TranslationPlanner();
    // 연속 문맥이 이전·이후 예산을 각각 사용하며 문단을 넘더라도 가까운 순서가 유지되는지 확인한다.
    @Test
    void immediateThreeThousandBeforeAndOneThousandAfterCrossParagraphsWithoutSkipping() {
        var source = units(IntStream.range(0, 10).mapToObj(i -> "字".repeat(1000)).toList());
        var chunk = chunk(source, "s5");
        assertThat(chunk.context().stream().map(SourceEpisode.Segment::id)).containsExactly("s2", "s3", "s4", "s6");

        // 결과 조각의 순서를 확인한 뒤 진단의 앞뒤 분량과 범위도 같은지 대조한다.
        var metadata = new ObjectMapper().valueToTree(chunk).path("contextSelection");
        assertThat(metadata.path("beforeCodePoints").asInt()).isEqualTo(3000);
        assertThat(metadata.path("afterCodePoints").asInt()).isEqualTo(1000);
        assertThat(metadata.path("beforeFirstOrder").asInt()).isEqualTo(2);
        assertThat(metadata.path("afterLastOrder").asInt()).isEqualTo(6);
    }
    // 가장 가까운 조각이 방향별 예산을 초과하면 더 먼 작은 조각을 찾지 않고 그 방향의 탐색을 멈춘다.
    @Test
    void nearestUnitThatDoesNotFitStopsThatDirectionInsteadOfJumpingToShorterFarUnits() {
        var source = units(List.of("遠", "大".repeat(2500), "近".repeat(1000), "対象", "次".repeat(1100), "遠"));
        var chunk = chunk(source, "s3");
        assertThat(chunk.context().stream().map(SourceEpisode.Segment::id)).containsExactly("s2");

        // 선택 결과가 확정된 후 양 방향 진단이 모두 예산 제약을 보고하는지 확인한다.
        var metadata = new ObjectMapper().valueToTree(chunk).path("contextSelection");
        assertThat(metadata.path("beforeStopReason").asText()).isEqualTo("NEAREST_UNIT_EXCEEDS_REMAINING_BUDGET");
        assertThat(metadata.path("afterStopReason").asText()).isEqualTo("NEAREST_UNIT_EXCEEDS_REMAINING_BUDGET");
    }
    // 보조 평면 문자는 한 코드 포인트로 세며 공백 조각도 연속 문맥과 예산에 포함된다.
    @Test
    void supplementaryCharactersCountOnceAndWhitespaceUnitsRemainContiguousAndCountRawCodePoints() {
        var source = units(List.of("遠", "😀".repeat(1499), "\n ", "対象", "😀".repeat(500), "\n", "次".repeat(500)));
        var chunk = chunk(source, "s3");
        assertThat(chunk.context().stream().map(SourceEpisode.Segment::id))
                .containsExactly("s0", "s1", "s2", "s4", "s5");

        // 공백이 포함된 원문 단위와 진단의 코드 포인트 합이 함께 맞는지 비교한다.
        var metadata = new ObjectMapper().valueToTree(chunk).path("contextSelection");
        assertThat(metadata.path("beforeCodePoints").asInt()).isEqualTo(1502);
        assertThat(metadata.path("afterCodePoints").asInt()).isEqualTo(501);
        assertThat(metadata.path("blankPolicy").asText()).isEqualTo("PRESERVE_AND_COUNT_RAW_CODE_POINTS");
    }
    // 기존 와이드 정책 지문과 대상 조각을 유지하며 연속 문맥은 원문 양 끝을 넘어가지 않는다.
    @Test
    void policyKeepsTargetsAndOldWideFingerprintAndHandlesSourceEdges() {
        var source = units(List.of("一", "二", "三"));
        var old = options(3, TranslationOptions.Context.WIDE);
        var changed = options(3, TranslationOptions.Context.CONTIGUOUS_WIDE_V2);
        assertThat(old.fingerprint())
                .isEqualTo(SentenceSegmenter.hash("novel-plan-v1|3|2|BALANCED|WIDE|32768|context-test"));
        assertThat(changed.fingerprint()).isNotEqualTo(old.fingerprint());
        assertThat(planner.plan(source, changed)
                           .chunks()
                           .stream()
                           .flatMap(c -> c.targets().stream())
                           .map(SourceEpisode.Segment::id))
                .containsExactly("s0", "s1", "s2");

        // 원래 대상 순서를 확인한 뒤 첫 번째와 마지막 조각의 한쪽 문맥만 존재하는 경우를 검사한다.
        assertThat(chunk(source, "s0").context().stream().map(SourceEpisode.Segment::id)).containsExactly("s1", "s2");
        assertThat(chunk(source, "s2").context().stream().map(SourceEpisode.Segment::id)).containsExactly("s0", "s1");
    }
    // 숫자로 식별되는 합성 원문에서 단위별 청크를 계획한 뒤 확인할 대상 ID가 들어 있는 청크를 찾아 반환한다.
    private TranslationPlanner.Chunk chunk(SourceEpisode source, String target) {
        int n = (int) source.segments().stream().filter(s -> !SourceText.isBlank(s.plainJa())).count();
        return planner.plan(source, options(n, TranslationOptions.Context.CONTIGUOUS_WIDE_V2))
                .chunks()
                .stream()
                .filter(c -> c.targets().stream().anyMatch(s -> s.id().equals(target)))
                .findFirst()
                .orElseThrow();
    }
    private TranslationOptions options(int n, TranslationOptions.Context context) {
        return new TranslationOptions(n, 2, TranslationOptions.Strategy.BALANCED, context, 32768, "context-test");
    }
    // 입력 문장 순서대로 문단·문장 ID가 독립적인 합성 회차를 만든다. 각 요소의 길이를 끝 오프셋으로 저장한다.
    private SourceEpisode units(List<String> text) {
        var segments = new ArrayList<SourceEpisode.Segment>();
        for (int i = 0; i < text.size(); i++)
            segments.add(new SourceEpisode.Segment(
                    "s" + i, "p" + i, i, i, 0, text.get(i).length(), text.get(i), text.get(i)));

        // 문장별 경계를 확정한 뒤 동일한 버전과 제목으로 묶어 테스트가 문맥 선택만 비교하도록 한다.
        return new SourceEpisode("source-test", SentenceSegmenter.VERSION, "題", null, null, segments);
    }
}
