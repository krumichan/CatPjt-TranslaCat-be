package jp.co.translacat.novel.infrastructure.ai;

import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.novel.domain.NovelProblem;
import jp.co.translacat.novel.domain.SourceEpisode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class StrictTranslationValidator {
    /**
     * 배열 형식의 결과를 원래 ID로 확인한 다음 요청이 선택한 결과 품질 검사를 실행한다.
     */
    public Map<String, String> validate(JsonNode output, List<SourceEpisode.Segment> expected,
            jp.co.translacat.novel.domain.TranslationOptions.ValidationPolicy policy) {
        var result = validate(output, expected);
        jp.co.translacat.novel.domain.TranslationContentGuard.validate(expected, result, policy);
        return result;
    }

    /**
     * ID를 키로 쓰는 결과 형식을 검증한 다음 선택된 결과 품질 정책에 맞는지 확인한다.
     */
    public Map<String, String> validateKeyed(JsonNode output, List<SourceEpisode.Segment> expected,
            jp.co.translacat.novel.domain.TranslationOptions.ValidationPolicy policy) {
        var result = validateKeyed(output, expected);
        jp.co.translacat.novel.domain.TranslationContentGuard.validate(expected, result, policy);
        return result;
    }

    /**
     * 배열 응답의 모든 대상 ID와 텍스트 형식을 검증하고 완전한 결과 사본을 반환한다.
     * @throws NovelProblem 항목 개수나 ID·본문 형식이 맞지 않을 때
     */
    public Map<String, String> validate(JsonNode output, List<SourceEpisode.Segment> expected) {
        if (output == null
                || !output.isObject()
                || output.size() != 1
                || !output.path("items").isArray()
                || output.path("items").size() != expected.size()) {
            throw invalid();
        }
        Set<String> allowed = new HashSet<>(expected.stream().map(SourceEpisode.Segment::id).toList());
        Map<String, String> result = new HashMap<>();

        // ID 대응을 완전히 확인한 청크만 저장한다. 모델 배열 순서는 화면 정렬에 사용하지 않는다.
        for (JsonNode item : output.path("items")) {
            if (!item.isObject() || item.size() != 2 || !item.path("id").isTextual()
                    || !item.path("text").isTextual()) {
                throw invalid();
            }
            String id = item.path("id").textValue();
            String text = item.path("text").textValue();
            if (!allowed.contains(id) || result.containsKey(id)
                    || jp.co.translacat.novel.domain.SourceText.isBlank(text) || text.length() > 12_000
                    || text.indexOf('\0') >= 0) {
                throw invalid();
            }
            result.put(id, text);
        }

        // ID와 값이 유효한 항목을 모두 읽었어도 요청 ID가 빠지지 않았는지 최종 확인한다.
        if (!result.keySet().equals(allowed)) {
            throw invalid();
        }
        return Map.copyOf(result);
    }

    private NovelProblem invalid() {
        return new NovelProblem("TRANSLATION_SCHEMA_INVALID", 502, true, 0);
    }

    /**
     * ID를 키로 받는 번역 응답에서 요청과 같은 항목을 모두 검사한다.
     * @return 입력 대상 순서로 구성한 읽기 전용 결과
     * @throws NovelProblem 응답의 키 집합, 텍스트 타입 또는 값이 계약과 다를 때
     */
    public Map<String, String> validateKeyed(JsonNode output, List<SourceEpisode.Segment> expected) {
        if (output == null || !output.isObject() || output.size() != expected.size())
            throw invalid();
        Set<String> allowed = new HashSet<>(expected.stream().map(SourceEpisode.Segment::id).toList());
        Set<String> returned = new HashSet<>();
        output.fieldNames().forEachRemaining(returned::add);
        if (!returned.equals(allowed))
            throw invalid();
        // 키 집합이 일치하면 모델의 응답 순서 대신 기존 입력 순서에 맞춰 각 값을 읽는다.
        Map<String, String> result = new java.util.LinkedHashMap<>();
        for (SourceEpisode.Segment segment : expected) {
            JsonNode item = output.get(segment.id());
            if (!item.isTextual())
                throw invalid();
            String text = item.textValue();
            if (jp.co.translacat.novel.domain.SourceText.isBlank(text) || text.length() > 12000
                    || text.indexOf('\0') >= 0)
                throw invalid();
            result.put(segment.id(), text);
        }
        return java.util.Collections.unmodifiableMap(result);
    }
}
