package jp.co.translacat.infrastructure.japanese;

import com.atilika.kuromoji.ipadic.Token;
import com.atilika.kuromoji.ipadic.Tokenizer;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class KuromojiFuriganaProcessor extends AbstractFuriganaProcessor {
    private final Tokenizer tokenizer;

    public KuromojiFuriganaProcessor() {
        this.tokenizer = new Tokenizer();
    }

    /** Kuromoji가 반환한 표면형 순서대로 한자 단어의 독음을 루비로 만든다. 분석 입력이 공백이면 그대로 반환한다. */
    @Override
    protected String analyzeWithEngine(String segment) {
        if (segment == null || segment.isBlank()) {
            return segment;
        }

        // 엔진 토큰 순서를 사용해 분석하지 않은 독음 표면형도 원문 위치에 출력한다.
        List<Token> tokens = tokenizer.tokenize(segment);
        StringBuilder result = new StringBuilder();

        for (Token token : tokens) {
            String surface = token.getSurface();
            String katakana = token.getReading();

            // 1. 읽기 정보가 없거나 한자가 포함되지 않은 경우 그대로 추가
            if (katakana == null || katakana.equals("*") || !containsKanji(surface)) {
                result.append(surface);
                continue;
            }

            // 2. 카타카나를 히라가나로 변환 및 루비 태그 생성
            String hiragana = convertKatakanaToHiragana(katakana);
            result.append(makeFineGrainedRuby(surface, hiragana));
        }

        return result.toString();
    }
}
