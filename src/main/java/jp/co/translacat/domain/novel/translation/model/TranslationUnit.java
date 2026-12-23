package jp.co.translacat.domain.novel.translation.model;

import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@ToString
public class TranslationUnit implements Translatable {
    private String rawJa;
    private String ja;
    private String ko;
    private String targetLanguage = "ko";
    private String translatedText;

    public TranslationUnit(String rawJa, String ja, String ko) {
        this.rawJa = rawJa;
        this.ja = ja;
        this.ko = ko;
    }

    public String getTranslatedText() {
        return "ko".equals(targetLanguage) ? ko : translatedText;
    }

    /**
     * 언어별 응답에 사용할 번역 단위의 사본을 만든다.
     * @param targetLanguage 표시할 대상 언어. 지원되는 언어 코드는 공통 정책으로 정규화한다.
     * @param translatedText 한국어 이외의 표시 언어에서 반환할 번역
     * @return 원문과 일본어 표시를 보존하고 목표 언어를 적용한 새 단위
     */
    public TranslationUnit forTarget(String targetLanguage, String translatedText) {
        String target = jp.co.translacat.novel.domain.NovelTargetLanguage.normalize(targetLanguage);

        // 대상 언어를 확정한 다음 새 응답 단위에 필요한 번역 필드만 복사한다.
        TranslationUnit copy = new TranslationUnit(rawJa, ja, "ko".equals(target) ? ko : null);
        copy.targetLanguage = target;
        copy.translatedText = translatedText;
        return copy;
    }

    public static TranslationUnit of(String rawJa) {
        return new TranslationUnit(rawJa, "", "");
    }

    public static TranslationUnit of(String rawJa, String ja, String ko) {
        return new TranslationUnit(rawJa, ja, ko);
    }

    public void setTranslated(String ja, String ko) {
        this.ja = ja;
        this.ko = ko;
    }

    public void setEmpty() {
        this.setTranslated("", "");
    }

    @Override
    public String getRawJa() {
        return this.rawJa;
    }

    @Override
    public void setKo(String ko) {
        this.ko = ko;
    }
}
