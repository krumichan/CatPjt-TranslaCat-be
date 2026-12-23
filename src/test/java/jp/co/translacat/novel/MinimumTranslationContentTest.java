package jp.co.translacat.novel;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.novel.domain.SourceEpisode;
import jp.co.translacat.novel.infrastructure.ai.StrictTranslationValidator;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

/** Independent structural probes; no target-language answer or corpus-specific replacement. */
class MinimumTranslationContentTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void sourceWithLettersOrDigitsCannotBeSavedAsOnlyPunctuationOrEmoji() {
        for (String source : List.of("鳥が来た。", "１２３", "١٢٣", "𠮷")) {
            for (String output : List.of("」", "……", "😀", "\u200b")) {
                assertThatThrownBy(() -> validate(source, output)).hasMessage("TRANSLATION_MINIMUM_CONTENT_INVALID");
            }
        }
    }
    @Test void symbolicSourceAndLegitimateNonKoreanOrNumericOutputAreNotLanguageFiltered() {
        for (String[] pair : List.of(new String[]{"……", "…"}, new String[]{"😀", "😺"},
                new String[]{"！！", "!?"}, new String[]{"猫。", "cat"}, new String[]{"猫。", "고양이"},
                new String[]{"１２３", "123"}, new String[]{"١٢٣", "١٢٣"}, new String[]{"𠮷", "𠮷"})) {
            assertThat(validate(pair[0], pair[1])).containsEntry("s0", pair[1]);
        }
    }
    // 같은 구두점 응답은 과거 검증에서 통과하고 최소 내용 정책에서는 배열·키드 형식 모두 거절되는지 확인한다.
    @Test
    void baselinePreservesItsValidationAndNewGuardIsIdenticalForArrayAndKeyedRestoration() throws Exception {
        String source = "鳥。";
        var segment = new SourceEpisode.Segment("canonical", "p0", 0, 0, 0, source.length(), source, source);
        var batch = jp.co.translacat.novel.infrastructure.ai.CompactTranslationBatch.of(List.of(segment));

        // 같은 문장과 응답값을 유지한 채 wire 형식만 바꿔 정책 효과를 비교한다.
        for (var shape : jp.co.translacat.novel.domain.TranslationOptions.ResponseShape.values()) {
            var output = shape == jp.co.translacat.novel.domain.TranslationOptions.ResponseShape.ARRAY_V2
                    ? json.readTree("{\"items\":[{\"id\":\"s0\",\"text\":\"」\"}]}")
                    : json.readTree("{\"s0\":\"」\"}");
            assertThat(batch.restore(output, shape)).containsEntry("canonical", "」");
            assertThatThrownBy(() -> batch.restore(output, shape,
                    jp.co.translacat.novel.domain.TranslationOptions.ValidationPolicy.MINIMUM_LETTER_DIGIT_V2))
                    .hasMessage("TRANSLATION_MINIMUM_CONTENT_INVALID");
        }
    }
    // 문자나 십진 숫자로 분류되지 않는 유니코드 값은 원문과 결과의 최소 내용 검사에서 같은 규칙으로 처리한다.
    @Test void unicodeOtherNumbersAndCombiningMarksAreNotDecimalDigitsOrLetters() {
        for (String source : List.of("Ⅷ", "²", "\u0301")) assertThat(validate(source, "…")).containsEntry("s0", "…");

        // 먼저 기호 원문에서는 기호 결과가 허용되는지 확인하고, 문자 원문에서는 기호만 있는 결과를 별도로 검사한다.
        for (String output : List.of("Ⅷ", "²", "\u0301"))
            assertThatThrownBy(() -> validate("八", output)).hasMessage("TRANSLATION_MINIMUM_CONTENT_INVALID");
    }
    private Map<String, String> validate(String source, String translated) {
        var segment = new SourceEpisode.Segment("s0", "p0", 0, 0, 0, source.length(), source, source);
        return new StrictTranslationValidator().validateKeyed(json.valueToTree(Map.of("s0", translated)), List.of(segment),
                jp.co.translacat.novel.domain.TranslationOptions.ValidationPolicy.MINIMUM_LETTER_DIGIT_V2);
    }
}
