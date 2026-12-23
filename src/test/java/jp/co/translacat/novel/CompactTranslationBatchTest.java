package jp.co.translacat.novel;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.SentenceSegmenter;
import jp.co.translacat.novel.domain.SourceEpisode;
import jp.co.translacat.novel.infrastructure.ai.CompactTranslationBatch;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

class CompactTranslationBatchTest {
    private final ObjectMapper json = new ObjectMapper();

    // 원문이 동일한 조각도 각각의 키로 복원되고 요청 목록 변경이나 응답 순서에 영향을 받지 않아야 한다.
    @Test
    void repeatedTextHasDistinctWireAndCanonicalIdsAndReversedOutputRestoresCorrectly() {
        // 준비
        List<SourceEpisode.Segment> source = segments("猫。猫。", "1");
        List<SourceEpisode.Segment> mutableInput = new ArrayList<>(source);
        CompactTranslationBatch batch = CompactTranslationBatch.of(mutableInput);
        // 요청 매핑을 만든 뒤 이전 목록을 비워 객체가 불변 사본을 유지하는지 검증한다.
        mutableInput.clear();

        // 실행
        var output = json.valueToTree(Map.of("items",
                List.of(Map.of("id", "s1", "text", "두 번째 고양이"), Map.of("id", "s0", "text", "첫 번째 고양이"))));
        // 응답 순서를 뒤집은 값도 요청의 별칭을 사용해 원래 조각 ID로 복원한다.
        var restored = batch.restore(output);

        // 검증: 요청 순서/텍스트로 추측하지 않고 해당 호출의 불변 대응만 사용한다.
        assertThat(batch.wireSegments()).extracting(SourceEpisode.Segment::id).containsExactly("s0", "s1");
        assertThat(restored).containsExactlyInAnyOrderEntriesOf(
                Map.of(source.get(0).id(), "첫 번째 고양이", source.get(1).id(), "두 번째 고양이"));
        assertThat(source).extracting(SourceEpisode.Segment::id).doesNotHaveDuplicates();
        assertThatThrownBy(() -> batch.wireSegments().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> restored.clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    // 누락·중복·추가·잘못된 타입의 응답을 모두 거부하고 잘못된 원래 ID가 같은 요청의 대상이 되지 않아야 한다.
    @Test
    void missingDuplicateExtraCanonicalAndWrongTypeIdsNeverPartiallyRestore() {
        // 준비
        List<SourceEpisode.Segment> source = segments("猫。犬。", "1");
        CompactTranslationBatch batch = CompactTranslationBatch.of(source);
        List<Object> invalid = List.of(List.of(Map.of("id", "s0", "text", "하나")),
                List.of(Map.of("id", "s0", "text", "하나"), Map.of("id", "s0", "text", "둘")),
                List.of(Map.of("id", "s0", "text", "하나"), Map.of("id", "s2", "text", "둘")),
                List.of(Map.of("id", "s0", "text", "하나"), Map.of("id", source.get(1).id(), "text", "둘")),
                List.of(Map.of("id", 0, "text", "하나"), Map.of("id", "s1", "text", "둘")));

        // 준비한 형태를 하나씩 복원해 검증을 통과하지 않은 일부 결과도 반환하지 않는지 확인한다.
        for (Object values : invalid) {
            assertThatThrownBy(() -> batch.restore(json.valueToTree(Map.of("items", values))))
                    .hasMessage("TRANSLATION_SCHEMA_INVALID");
        }
        assertThatThrownBy(() -> CompactTranslationBatch.of(List.of(source.getFirst(), source.getFirst())))
                .hasMessage("TRANSLATION_BATCH_INVALID");
    }

    // 별칭이 같은 두 요청의 매핑이 동시에 대조돼도 원래 회차별로 독립적이어야 한다.
    @Test
    void concurrentCallsUsingSameAliasesCannotCrossTheirCanonicalMappings() throws Exception {
        // 준비: 다른 회차의 같은 text는 다른 canonical ID 집합을 가진다.
        List<SourceEpisode.Segment> first = segments("猫。犬。", "1");
        List<SourceEpisode.Segment> second = segments("猫。犬。", "2");
        CompactTranslationBatch a = CompactTranslationBatch.of(first);
        CompactTranslationBatch b = CompactTranslationBatch.of(second);
        var output = json.valueToTree(
                Map.of("items", List.of(Map.of("id", "s0", "text", "고양이"), Map.of("id", "s1", "text", "개"))));
        var executor = Executors.newFixedThreadPool(4);

        try {
            // 실행 및 검증
            List<java.util.concurrent.Future<?>> requests = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                boolean even = i % 2 == 0;
                requests.add(executor.submit(() -> {
                    // 동일한 응답을 번갈아 다른 회차의 매핑으로 복원해 해당 회차 ID만 반환되는지 비교한다.
                    var restored = (even ? a : b).restore(output);
                    assertThat(restored.keySet())
                            .containsExactlyInAnyOrderElementsOf(
                                    (even ? first : second).stream().map(SourceEpisode.Segment::id).toList());
                }));
            }
            // 모든 비동기 검증을 회수한 뒤 실행기를 정리한다.
            for (var request : requests) {
                request.get(3, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private List<SourceEpisode.Segment> segments(String text, String episode) {
        return new SentenceSegmenter()
                .segment(new EpisodeKey("syosyetu", "n123aa", episode), "題", List.of(text), null, null)
                .segments();
    }
}
