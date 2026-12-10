package jp.co.translacat.novel.infrastructure.ai;

import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.novel.domain.NovelProblem;
import jp.co.translacat.novel.domain.SourceEpisode;
import jp.co.translacat.novel.domain.TranslationOptions;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** 한 Provider 요청 안에서만 유효한 짧은 ID와 canonical ID의 불변 일대일 대응. */
public final class CompactTranslationBatch {
    private final List<SourceEpisode.Segment> wireSegments;
    private final Map<String, String> canonicalByWire;

    private CompactTranslationBatch(List<SourceEpisode.Segment> wireSegments, Map<String, String> canonicalByWire) {
        this.wireSegments = List.copyOf(wireSegments);
        this.canonicalByWire = Map.copyOf(canonicalByWire);
    }

    /**
     * 한 번의 번역 요청에서 사용할 순서별 짧은 ID와 원래 ID의 일대일 대응을 만든다.
     * @param source 원래 ID가 서로 다른 번역 대상 목록
     * @return 같은 순서와 원문 좌표를 유지한 요청용 조각 및 복원 테이블
     * @throws NovelProblem 목록 크기나 원래 ID의 유일성 계약을 위반할 때
     */
    public static CompactTranslationBatch of(List<SourceEpisode.Segment> source) {
        if (source == null || source.isEmpty() || source.size() > 3000) {
            throw new NovelProblem("TRANSLATION_BATCH_INVALID", 500);
        }
        List<SourceEpisode.Segment> wire = new ArrayList<>();
        Map<String, String> ids = new HashMap<>();
        var canonicalIds = new HashSet<String>();

        // 원문 text가 같아도 서로 다른 위치의 canonical ID를 합치지 않는다.
        for (int index = 0; index < source.size(); index++) {
            SourceEpisode.Segment segment = source.get(index);
            if (segment == null || segment.id() == null || !canonicalIds.add(segment.id())) {
                throw new NovelProblem("TRANSLATION_BATCH_INVALID", 500);
            }
            // 원래 ID가 유효한 경우에만 순서 기반 별칭을 부여한다. 위치와 원문은 그대로 전달한다.
            String alias = "s" + index;
            ids.put(alias, segment.id());
            wire.add(new SourceEpisode.Segment(alias, segment.paragraphId(), segment.order(), segment.paragraphIndex(),
                    segment.startOffset(), segment.endOffset(), segment.rawJa(), segment.plainJa(),
                    segment.rubyTokens()));
        }
        return new CompactTranslationBatch(wire, ids);
    }

    public List<SourceEpisode.Segment> wireSegments() {
        return wireSegments;
    }

    public Map<String, String> restore(JsonNode output) {
        return restore(output, TranslationOptions.ResponseShape.ARRAY_V2);
    }
    public Map<String, String> restore(JsonNode output, TranslationOptions.ResponseShape shape) {
        return restore(output, shape, TranslationOptions.ValidationPolicy.BASIC_V1);
    }
    /**
     * 요청 형식과 품질 정책으로 응답을 검증한 뒤 새 결과를 원래 조각 ID로 복원한다.
     * @return 입력 조각 순서대로 보존한 읽기 전용 번역 맵
     */
    public Map<String, String> restore(
            JsonNode output, TranslationOptions.ResponseShape shape, TranslationOptions.ValidationPolicy policy) {
        // 누락·중복·추가·잘못된 타입을 모두 검사한 후에만 canonical ID로 복원한다.
        Map<String, String> validated = shape != TranslationOptions.ResponseShape.ARRAY_V2
                ? new StrictTranslationValidator().validateKeyed(output, wireSegments, policy)
                : new StrictTranslationValidator().validate(output, wireSegments, policy);

        // 응답 전체를 검증한 이후에만 원래 순서와 원래 ID로 매핑해 일부 결과가 저장 경계에 새지 않게 한다.
        Map<String, String> restored = new java.util.LinkedHashMap<>();
        wireSegments.forEach(segment -> restored.put(canonicalByWire.get(segment.id()), validated.get(segment.id())));
        return java.util.Collections.unmodifiableMap(restored);
    }
}
