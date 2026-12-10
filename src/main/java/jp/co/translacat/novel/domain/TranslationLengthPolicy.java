package jp.co.translacat.novel.domain;

/** 원문 대상량으로 한 번 선택한 불변 정책을 계획·캐시·계측이 공유한다. 운영 기본값은 FIXED다. */
public final class TranslationLengthPolicy {
    public static final String VERSION = "eligible-cp-le1000-n2c2-gt1000-n8c8-v1";
    public static final String PROFILE = "gpt-6.1-sol|sol-6.1-low-v1|2026-10-04.1|low|32768|default";

    public record Resolution(String sourceRevision, TranslationOptions options, int sourceCodePoints,
            String policyVersion, String band) {}

    private TranslationLengthPolicy() {
    }

    /**
     * 원문의 대상 문자 수에 맞춰 계획·저장 키가 함께 사용할 번역 정책을 확정한다.
     * @param source 번역 대상 수를 계산할 원문 버전
     * @param base 호출부가 선택한 기본 실행 옵션
     * @return 원문 리비전과 대상량을 포함한 불변 정책 결정
     * @throws NovelProblem 자동 선택 정책의 필수 실행 조건이 맞지 않을 때
     */
    public static Resolution resolve(SourceEpisode source, TranslationOptions base) {
        int size =
                source.segments().stream().mapToInt(segment -> SourceText.eligibleCodePoints(segment.plainJa())).sum();
        if (base.lengthPolicy() == TranslationOptions.LengthPolicy.FIXED) {
            return new Resolution(source.revision(), base, size, "fixed-v1", "FIXED");
        }

        // 동결한 기술 조건과 다른 설정을 같은 선택 정책 이름으로 실행하지 않는다.
        if (!PROFILE.equals(base.profileIdentity()) || base.maxOutputTokens() != 32768
                || base.strategy() != TranslationOptions.Strategy.SEMANTIC
                || base.context() != TranslationOptions.Context.CONTIGUOUS_WIDE_V2
                || base.segmentationPolicy() != SentenceSegmenter.Policy.LEGACY_V1
                || base.responseShape() != TranslationOptions.ResponseShape.KEYED_V4
                || base.validationPolicy() != TranslationOptions.ValidationPolicy.MINIMUM_LETTER_DIGIT_V2
                || base.annotationPolicy() != TranslationOptions.AnnotationPolicy.SOURCE_RUBY_V1) {
            throw new NovelProblem("LENGTH_POLICY_CONFIGURATION_MISMATCH", 503);
        }

        // 1000은 검증 후보의 명시 경계다. 경계 주변의 번역 품질을 실측한 최적값이라는 뜻은 아니다.
        boolean shortSource = size <= 1000;
        int requested = shortSource ? 2 : 8;

        // 길이 구간을 결정한 뒤 작업 수와 동시성만 바꾼 옵션을 만들어 동일한 리비전에 연결한다.
        var options = new TranslationOptions(requested, requested, base.strategy(), base.context(),
                base.maxOutputTokens(), base.profileIdentity(), base.responseShape(), base.segmentationPolicy(),
                base.validationPolicy(), base.annotationPolicy(), base.lengthPolicy());
        return new Resolution(source.revision(), options, size, VERSION, shortSource ? "UP_TO_1000" : "ABOVE_1000");
    }
}
