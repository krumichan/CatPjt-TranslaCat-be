package jp.co.translacat.novel.domain;

import java.util.List;
import java.util.Map;

/** 문자 정보가 전혀 없는 대체값을 거부한다. 번역의 의미나 목표 언어를 판정하지 않는다. */
public final class TranslationContentGuard {
    private TranslationContentGuard() {
    }
    /**
     * 요청한 검증 정책에서 문자나 숫자가 있는 원문의 번역 결과에 최소한의 텍스트가 있는지 확인한다.
     * @param source 원문 조각
     * @param translated 조각 ID별 번역 결과
     * @param policy 현재 작업에서 선택한 결과 검증 정책
     * @throws NovelProblem 최소 데이터 기준을 충족하지 않은 번역 결과가 있는 경우
     */
    public static void validate(List<SourceEpisode.Segment> source, Map<String, String> translated,
            TranslationOptions.ValidationPolicy policy) {
        if (policy != TranslationOptions.ValidationPolicy.MINIMUM_LETTER_DIGIT_V2)
            return;
        // 최소 문자 정책이 적용되는 경우에만 ID별 원문과 번역을 대조한다.
        for (var segment : source) {
            String text = translated.get(segment.id());
            // 보조 평면을 포함한 Unicode 문자(L*)와 십진 숫자(Nd)를 코드 포인트 단위로 확인한다.
            if (segment.plainJa().codePoints().anyMatch(Character::isLetterOrDigit)
                    && (text == null || text.codePoints().noneMatch(Character::isLetterOrDigit))) {
                throw new NovelProblem("TRANSLATION_MINIMUM_CONTENT_INVALID", 502, true, 0);
            }
        }
    }
}
