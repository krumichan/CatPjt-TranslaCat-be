package jp.co.translacat.novel;

import jp.co.translacat.novel.domain.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.stream.IntStream;
import static org.assertj.core.api.Assertions.*;

class TranslationPlannerTest {
    private final EpisodeKey key = new EpisodeKey("syosyetu", "n123aa", "1");
    private final TranslationPlanner planner = new TranslationPlanner();

    // 요청 청크 수와 동시성을 각각 계산하고 원문의 모든 대상이 순서대로 한 번씩 포함되는지 검사한다.
    @Test
    void requestedChunksAndConcurrencyAreIndependentAndEveryTargetOccursExactlyOnce() {
        var source = source(IntStream.range(0, 180).mapToObj(i -> "番号" + i + "の猫が歩いた。犬も歩いた。").toList());
        var ids = source.segments().stream().map(SourceEpisode.Segment::id).toList();

        // 기준 ID 순서를 먼저 고정하고 여러 청크 수와 동시성 조합에서 결과를 비교한다.
        for (int n : new int[] {1, 2, 3, 5, 8, 10, 16}) {
            for (int c : new int[] {1, 2, 4, 5, 6, 8, 10}) {
                if (c > n)
                    continue;
                var plan = planner.plan(source, options(n, c, "BALANCED", "SMALL", 32768));
                assertThat(plan.requestedN()).isEqualTo(n);
                assertThat(plan.actualN()).isEqualTo(n);
                assertThat(plan.effectiveC()).isEqualTo(c);
                assertThat(plan.chunks()
                                   .stream()
                                   .flatMap(chunk -> chunk.targets().stream())
                                   .map(SourceEpisode.Segment::id))
                        .containsExactlyElementsOf(ids);
                assertThat(plan.chunks()).allSatisfy(chunk -> assertThat(chunk.targets()).isNotEmpty());
            }
        }
    }

    // 출력 한도와 적은 대상 수가 실제 계획에 반영되며 원문 조각을 자르거나 빈 청크를 만들지 않는지 확인한다.
    @Test
    void outputSafetyAndTooFewSentencesReportActualPlanWithoutTruncatingOrEmptyChunks() {
        var source = source(List.of("猫".repeat(1000) + "。", "犬".repeat(1000) + "。", "鳥。"));

        // 먼저 작은 출력 예산이 계획을 추가 분리하는지 확인한다.
        var bounded = planner.plan(source, options(1, 10, "BALANCED", "SMALL", 4096));
        assertThat(bounded.actualN()).isGreaterThan(1);
        assertThat(bounded.adjustmentReasons()).contains("OUTPUT_TOKEN_SAFETY");
        assertThat(bounded.effectiveC()).isEqualTo(Math.min(10, bounded.actualN()));

        // 같은 원문에 더 많은 청크를 요청해 대상 수가 상한으로 적용되는지 따로 확인한다.
        var few = planner.plan(source, options(10, 10, "BALANCED", "SMALL", 32768));
        assertThat(few.actualN()).isEqualTo(3);
        assertThat(few.adjustmentReasons()).contains("FEWER_TARGET_SEGMENTS");
        assertThat(bounded.chunks().stream().flatMap(c -> c.targets().stream()).map(SourceEpisode.Segment::plainJa))
                .containsExactlyElementsOf(source.segments().stream().map(SourceEpisode.Segment::plainJa).toList());
    }

    // 의미 기준으로 분리해도 문단을 통째로 유지할 수 있고 참조 문맥은 대상 ID에 포함되지 않는다.
    @Test
    void semanticBoundariesPreferWholeParagraphsAndContextNeverBecomesTarget() {
        var source =
                source(List.of("「猫がいる。」「本当だ。」", "二人は歩いた。橋を渡った。", "雨が降った。傘を開いた。"));

        // 문단 개수와 같은 청크 수를 요청한 뒤 경계와 참조·대상 ID의 구분을 확인한다.
        var plan = planner.plan(source, options(3, 2, "SEMANTIC", "WIDE", 32768));
        assertThat(plan.chunks()).hasSize(3);
        assertThat(plan.chunks()).allSatisfy(chunk -> {
            assertThat(chunk.targets().stream().map(SourceEpisode.Segment::paragraphId).distinct()).hasSize(1);
            assertThat(chunk.context().stream().map(SourceEpisode.Segment::id))
                    .doesNotContainAnyElementsOf(chunk.targets().stream().map(SourceEpisode.Segment::id).toList());
        });
    }

    // 실행 구성의 지문은 명시 설정에 따라 바뀌고 기존 분절 단위의 ID는 계획의 변경으로 바뀌지 않아야 한다.
    @Test
    void policyIdentityIncludesAllExplicitPlanAndExecutionChoicesButCanonicalIdsStayFixed() {
        var source = source(List.of("同じ文。同じ文。同じ文。"));
        var small = options(2, 1, "BALANCED", "SMALL", 32768);
        assertThat(small.fingerprint()).isNotEqualTo(options(2, 2, "BALANCED", "SMALL", 32768).fingerprint());
        assertThat(small.fingerprint()).isNotEqualTo(options(2, 1, "BALANCED", "WIDE", 32768).fingerprint());
        assertThat(small.fingerprint()).isNotEqualTo(options(2, 1, "SEMANTIC", "SMALL", 32768).fingerprint());

        // 정책 지문 차이를 확인한 뒤 같은 원문에서 생성한 계획이 원래 ID를 유지하는지 검증한다.
        assertThat(planner.plan(source, small)
                           .chunks()
                           .stream()
                           .flatMap(c -> c.targets().stream())
                           .map(SourceEpisode.Segment::id))
                .containsExactlyElementsOf(source.segments().stream().map(SourceEpisode.Segment::id).toList());
    }

    private SourceEpisode source(List<String> paragraphs) {
        return new SentenceSegmenter().segment(key, "題", paragraphs, null, null);
    }
    private TranslationOptions options(int n, int c, String strategy, String context, int output) {
        return new TranslationOptions(n, c, TranslationOptions.Strategy.valueOf(strategy),
                TranslationOptions.Context.valueOf(context), output, "profile-test");
    }
}
