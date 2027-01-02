package jp.co.translacat.domain.screentranslation;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 관리자 CPU와 브라우저가 같은 입력에 같은 힌트를 사용한다. 요청 간 대사와 사용자 정보를 보관하지 않는다. */
final class ScreenTranslationPrompt {
    private record Term(String japanese, String korean) {
    }

    private static final List<Term> TERMS = List.of(
            new Term("回復薬", "회복약"), new Term("宝箱", "보물 상자"), new Term("経験値", "경험치"),
            new Term("戦闘不能", "전투 불능"), new Term("所持品", "소지품"),
            new Term("冒険者", "모험가"), new Term("装備品", "장비"), new Term("進行度", "진행도"),
            new Term("討伐", "토벌"), new Term("クエスト", "퀘스트"), new Term("報酬", "보상"));
    private static final List<Term> IDIOMS = List.of(
            new Term("腕に覚えがある", "실력에 자신이 있다"), new Term("腕に覚えのある", "실력에 자신 있는"),
            new Term("腕に覚えがあれば", "실력에 자신이 있다면"), new Term("手を貸してくれ", "도와줘"),
            new Term("足を引っ張る", "발목을 잡다"));
    private static final Pattern CASUAL = Pattern.compile(
            "(?:てくれ|でくれ|くれよ|するなよ|だぞ|だぜ|行け|だよ|だな|だろ|るぞ|こうぜ|待ってろ)$");
    private static final Pattern POLITE = Pattern.compile("(?:ください|ました|ます|ますか|ません|でしょう|です|ですか|ましょう)$");
    private static final Pattern KOREAN_CASUAL = Pattern.compile("(?:[아어해] ?줘|할게|갈게|가자|마라|거야|있어|없어)$");

    private ScreenTranslationPrompt() {
    }

    // 지시문 분리 기호를 무력화한다. 인식 원문과 한도 산정은 그대로 두고 모델 입력만 구성한다.
    static String build(boolean game, String source, String text) {
        boolean japanese = "ja".equals(source);
        String from = japanese ? "Japanese" : "Korean";
        String to = japanese ? "Korean" : "Japanese";
        String plain = text.replace("<｜", "＜｜").replace("<|", "＜|")
                .replaceAll("<(end_of_turn|start_of_turn|eos|bos|/s)>", "＜$1＞");
        String ending = plain.strip().replaceAll("[！!。？?.…」』\"’]+$", "");
        String glossary = glossary(game, japanese, plain, ending);
        String style = "";

        // 짧은 UI와 한국어 입력은 경어를 강제하지 않는다. Anyder에서 자동 존댓말 지정은 제외한다.
        if (japanese && (!game || !glossary.isEmpty()) && CASUAL.matcher(ending).find()) {
            style = "반말";
        } else if (japanese && !game && !glossary.isEmpty() && POLITE.matcher(ending).find()) {
            style = "존댓말";
        }

        // 각 모델의 번역 지시와 출력 시작 형식을 보존한다.
        if (game) {
            String guide = style.isEmpty() ? "" : "Style: " + style + "\n";
            String terms = glossary.isEmpty() ? "" : "Glossary:\n" + glossary + "\n";
            return guide + terms + "Translate this from " + from + " to " + to + ":\n"
                    + from + ": " + plain + "\n" + to + ":";
        }
        String hint = glossary.isEmpty() ? "" : "Reference the following translations:\n" + glossary;
        String instruction = "Translate the following text into " + to
                + ". Output only the translation without any explanation:";
        if (!style.isEmpty()) {
            instruction = "Please translate the following text into " + to
                    + ". Note that the translation style must strictly conform to [" + style + "]:";
        } else if (!glossary.isEmpty()) {
            instruction = "Translate the following text into " + to
                    + ". Note that you must ONLY output the translated result without any additional explanation:";
        }
        return hint + instruction + "\n" + plain;
    }

    // 브라우저의 context.mjs와 같은 순서로 관용어를 우선하며 현재 원문에 있는 용어만 네 개까지 사용한다.
    private static String glossary(boolean game, boolean japanese, String plain, String ending) {
        // Anyder가 한국어 외래어를 그대로 음차하는 경우 표준 게임 용어를 알려 준다.
        if (!japanese && game) {
            return plain.contains("던전") ? "던전 => ダンジョン\n" : "";
        }
        if (!japanese && !KOREAN_CASUAL.matcher(ending).find()) {
            return "";
        }
        var candidates = new ArrayList<Term>();
        if (japanese) candidates.addAll(IDIOMS);
        if (!game) candidates.addAll(TERMS);

        StringBuilder result = new StringBuilder();
        int count = 0;
        for (Term term : candidates) {
            String word = japanese ? term.japanese() : term.korean();
            if (!plain.contains(word)) continue;
            result.append(word).append(game ? " => " : " translates to ")
                    .append(japanese ? term.korean() : term.japanese()).append('\n');
            if (++count == 4) {
                break;
            }
        }
        return result.toString();
    }
}
