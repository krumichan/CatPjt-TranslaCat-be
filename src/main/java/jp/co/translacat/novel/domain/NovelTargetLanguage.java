package jp.co.translacat.novel.domain;

/** 소설의 일본어 원문과 번역 목표 언어를 구분한다. 이전 요청은 한국어로 유지한다. */
public final class NovelTargetLanguage {
    private NovelTargetLanguage() {
    }

    /**
     * 회차 번역 목표 언어를 정규화한다. 이전 요청에서 필드를 생략하면 한국어를 선택한다.
     * @param value 번역 언어 코드. 없으면 null
     * @return 정규화된 한국어 또는 영어 코드
     * @throws NovelProblem 지원하지 않는 언어 또는 빈 문자열을 보낸 경우
     */
    public static String normalize(String value) {
        if (value == null)
            return "ko";
        // 명시한 값은 서버 기본 언어 설정의 영향을 받지 않도록 일정한 규칙으로 변환해 검증한다.
        String language = value.trim().toLowerCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("ko", "en").contains(language)) {
            throw new NovelProblem("TRANSLATION_TARGET_LANGUAGE_INVALID", 400);
        }
        return language;
    }
}
