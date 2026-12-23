package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.novelgateway.NovelExpressionController.Selection;
import jp.co.translacat.infrastructure.japanese.SudachiFuriganaProcessor;
import jp.co.translacat.infrastructure.japanese.SudachiFuriganaProcessor.Lexeme;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import jp.co.translacat.novel.infrastructure.ai.OpenAiExecutionAdapter;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class NovelExpressionServiceTest {
    // 같은 용언을 눌러도 재활용하고, 선택 범위와 번역 언어는 캐시를 분리한다.
    @Test
    void distinguishesInflectionPhraseAndLanguage() {
        var json = new ObjectMapper();
        var processor = mock(SudachiFuriganaProcessor.class);
        var ai = mock(OpenAiExecutionAdapter.class);
        var service = new NovelExpressionService(processor, ai);
        var source = json.valueToTree(Map.of("revision", "r", "segments",
                List.of(Map.of("id", "a", "plainJa", "🌸振り返った。"))));
        when(processor.novelWords("🌸振り返った。")).thenReturn(List.of(
                new Lexeme(2, 6, "振り返る", "ふりかえっ", "動詞"), new Lexeme(6, 7, "た", "た", "助動詞")));
        when(ai.explainExpression(anyString(), anyMap(), anyMap())).thenReturn(json.valueToTree(Map.of(
                "meaning", "뒤돌아보다", "grammar", "동사", "example", "振り返る。", "translation", "뒤돌아본다.")));

        // 어미와 어간을 각각 누른 다음 구문을 직접 선택하고 언어도 바꾼다.
        var word = service.explain(source, new Selection("r", "a", 6, null, "ko"));
        var same = service.explain(source, new Selection("r", "a", 2, null, "ko"));
        var phrase = service.explain(source, new Selection("r", "a", 2, 7, "ko"));
        service.explain(source, new Selection("r", "a", 2, null, "en"));

        assertEquals("振り返った", word.surface());
        assertEquals("振り返る", word.lemma());
        assertEquals("ふりかえった", word.reading());
        assertEquals(word, same);
        assertEquals("振り返った", phrase.lemma());
        verify(ai, times(3)).explainExpression(anyString(), anyMap(), anyMap());
    }

    // 원문 리비전이 바뀌었거나 서로게이트 쌍을 가르면 모델을 호출하지 않는다.
    @Test
    void rejectsStaleAndInvalidOffsetsBeforeModel() {
        var ai = mock(OpenAiExecutionAdapter.class);
        var service = new NovelExpressionService(mock(SudachiFuriganaProcessor.class), ai);
        var source = new ObjectMapper().valueToTree(Map.of("revision", "r", "segments",
                List.of(Map.of("id", "a", "plainJa", "🌸花"))));

        for (var pick : List.of(new Selection("old", "a", 2, null, "ko"),
                new Selection("r", "a", 1, null, "ko"), new Selection("r", "a", 0, 1, "en"))) {
            assertThrows(NovelGatewayException.class, () -> service.explain(source, pick));
        }
        verifyNoInteractions(ai);
    }
}
