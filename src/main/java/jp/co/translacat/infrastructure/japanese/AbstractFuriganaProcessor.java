package jp.co.translacat.infrastructure.japanese;

import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;

public abstract class AbstractFuriganaProcessor {
    protected volatile Map<String, String> cachedDict = Map.of();

    protected abstract String analyzeWithEngine(String segment);

    /** 입력 사전을 길이가 긴 표기부터 정렬한 읽기 전용 스냅샷으로 교체한다. 같은 길이는 표기 순으로 비교한다. */
    public void syncCachedDict(Map<String, String> newDict) {
        // 긴 등록어부터 적용하고, 요청 중에는 비워진 사전이 보이지 않도록 한 번에 교체한다.
        Map<String, String> ordered = new LinkedHashMap<>();
        newDict.entrySet()
                .stream()
                .sorted(Map.Entry.<String, String>comparingByKey(
                        Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder())))
                .forEach(entry -> ordered.put(entry.getKey(), entry.getValue()));
        this.cachedDict = Collections.unmodifiableMap(ordered);
    }

    /** 한 사전 스냅샷으로 일반 텍스트의 승인 표기를 찾아 루비를 생성한다. 기존 루비 구간과 비어 있는 텍스트는 그대로 반환한다. */
    protected String preProcessWithDict(String rawJa) {
        // 처리 중 사전이 교체돼도 한 요청에서 이전 사전과 새 사전이 섞이지 않도록 참조를 한 번 저장한다.
        Map<String, String> dictionary = cachedDict;
        if (rawJa == null || rawJa.isBlank() || dictionary.isEmpty())
            return rawJa;

        // 이미 발음이 지정된 부분을 보존하고 일반 텍스트에서만 사용자 사전을 적용한다.
        String[] parts = rawJa.split("(?=<ruby)|(?<=</ruby>)");
        StringBuilder sb = new StringBuilder();

        for (String part : parts) {
            if (part.startsWith("<ruby")) {
                sb.append(part);
            } else {
                // 가장 긴 일치를 한 번만 소비한다. 삽입한 ruby를 짧은 항목으로 다시 치환하지 않는다.
                for (int offset = 0; offset < part.length();) {
                    Map.Entry<String, String> match = null;
                    for (Map.Entry<String, String> entry : dictionary.entrySet()) {
                        if (!entry.getKey().isEmpty() && part.startsWith(entry.getKey(), offset)) {
                            match = entry;
                            break;
                        }
                    }
                    if (match == null) {
                        sb.append(part.charAt(offset++));
                    } else {
                        sb.append(this.makeFineGrainedRuby(match.getKey(), match.getValue()));
                        offset += match.getKey().length();
                    }
                }
            }
        }
        return sb.toString();
    }

    public String resolveDetailedRuby(String surface, String reading) {
        if (surface == null || reading == null)
            return surface;
        return this.makeFineGrainedRuby(surface, reading);
    }

    /** 사전으로 확정된 루비를 먼저 반영하고 남은 구간만 선택한 형태소 분석기로 처리한다. null과 공백은 입력 그대로다. */
    public String convertToRuby(String rawJa) {
        if (rawJa == null || rawJa.isBlank())
            return rawJa;

        // 사용자 사전으로 먼저 표시해 분석기가 이미 확정한 발음을 다시 계산하지 않게 한다.
        String preProcessed = preProcessWithDict(rawJa);
        StringBuilder finalResult = new StringBuilder();
        String[] parts = preProcessed.split("(?=<ruby)|(?<=</ruby>)");

        // 사전 처리 뒤의 루비 경계를 따라 기존 태그를 복사하고 다른 부분에만 엔진을 호출한다.
        for (String part : parts) {
            if (part.startsWith("<ruby")) {
                finalResult.append(part);
            } else {
                finalResult.append(this.analyzeWithEngine(part));
            }
        }
        return finalResult.toString();
    }

    /**
     * 공통: 문자열 내에 한자가 포함되어 있는지 확인
     */
    protected boolean containsKanji(String surface) {
        if (surface == null)
            return false;
        return surface.codePoints().anyMatch(this::isKanji);
    }

    protected boolean isKanji(char c) {
        return isKanji((int) c);
    }

    /** 공통 CJK 블록과 일본어 표기에 포함하는 반복·약자 문자를 한자 범위로 분류한다. */
    protected boolean isKanji(int codePoint) {
        Character.UnicodeBlock block = Character.UnicodeBlock.of(codePoint);
        if (block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A) {
            return true;
        }
        // 일반 코드 블록 검사 후 독음 처리에서 함께 다루는 일본어 기호를 따로 확인한다.
        return switch (codePoint) {
            case 0x3005, 0x3006, 0x30F6 -> true;
            default -> false;
        };
    }

    /**
     * 대응하는 히라가나가 있는 가타카나 범위만 변환하고 다른 문자와 기호는 그대로 반환한다.
     */
    protected String convertKatakanaToHiragana(String katakana) {
        StringBuilder stringBuilder = new StringBuilder();
        for (char c : katakana.toCharArray()) {
            if (c >= 'ァ' && c <= 'ヶ') {
                stringBuilder.append((char) (c - 0x60));
            } else {
                stringBuilder.append(c);
            }
        }
        return stringBuilder.toString();
    }

    /**
     * 표면형의 연속 한자에 독음을 붙인다. 오쿠리가나처럼 원문과 공통인 문자를 경계로 사용하며 독음 없음은 원문 그대로 돌려준다.
     */
    protected String makeFineGrainedRuby(String surface, String reading) {
        if (surface.equals(reading) || reading.equals("*"))
            return surface;

        StringBuilder sb = new StringBuilder();
        int sIdx = 0;
        int rIdx = 0;

        // 표면형과 독음 위치를 따로 유지해 한자에만 태그를 붙이고 이후 문자를 중복 소비하지 않는다.
        while (sIdx < surface.length()) {
            char sChar = surface.charAt(sIdx);

            if (isKanji(sChar)) {
                int sStart = sIdx;
                // 연속된 한자 뭉치 찾기
                while (sIdx < surface.length() && isKanji(surface.charAt(sIdx))) {
                    sIdx++;
                }
                String kanjiPart = surface.substring(sStart, sIdx);

                // 한자 뒤에 오는 글자(오쿠리가나)를 기준으로 reading에서 위치 찾기
                if (sIdx < surface.length()) {
                    char nextChar = surface.charAt(sIdx);
                    int nextRIdx = -1;

                    // 남은 표면형 길이로 검색 상한을 잡고 뒤에서 찾는다. 같은 오쿠리가나가 독음에 반복되어도 경계 후보를 구분한다.
                    for (int i = reading.length() - (surface.length() - sIdx); i >= rIdx; i--) {
                        if (i < reading.length() && isMatch(reading.charAt(i), nextChar)) {
                            nextRIdx = i;
                            break;
                        }
                    }

                    if (nextRIdx != -1) {
                        String readingPart = reading.substring(rIdx, nextRIdx);
                        sb.append("<ruby>").append(kanjiPart).append("<rt>").append(readingPart).append("</rt></ruby>");
                        rIdx = nextRIdx;
                    } else {
                        sb.append("<ruby>")
                                .append(kanjiPart)
                                .append("<rt>")
                                .append(reading.substring(rIdx))
                                .append("</rt></ruby>");
                        rIdx = reading.length();
                    }
                } else {
                    // 단어 끝이 한자인 경우
                    sb.append("<ruby>")
                            .append(kanjiPart)
                            .append("<rt>")
                            .append(reading.substring(rIdx))
                            .append("</rt></ruby>");
                    rIdx = reading.length();
                }
            } else {
                // 한자가 아닌 경우 (히라가나/가타카나/기호 등) 그대로 통과
                sb.append(sChar);
                if (rIdx < reading.length() && isMatch(sChar, reading.charAt(rIdx))) {
                    rIdx++;
                }
                sIdx++;
            }
        }
        return sb.toString();
    }

    private int findNextMatchingIndex(String reading, int start, char tail) {
        for (int i = start; i < reading.length(); i++) {
            if (isMatch(reading.charAt(i), tail))
                return i;
        }
        return -1;
    }

    // 두 글자의 직접 일치 여부를 보고, 히라가나와 대응하는 가타카나도 동일하게 비교한다.
    private boolean isMatch(char c1, char c2) {
        if (c1 == c2)
            return true;
        char h1 = (c1 >= 'ァ' && c1 <= 'ヶ') ? (char) (c1 - 0x60) : c1;
        char h2 = (c2 >= 'ァ' && c2 <= 'ヶ') ? (char) (c2 - 0x60) : c2;
        return h1 == h2;
    }
}
