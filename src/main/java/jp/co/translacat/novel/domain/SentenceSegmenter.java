package jp.co.translacat.novel.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

public final class SentenceSegmenter {
    public static final String VERSION = "ja-boundaries-v1";
    public enum Policy {
        LEGACY_V1(VERSION),
        QUOTE_V2("ja-boundaries-v2-quotes");
        private final String version;
        Policy(String version) {
            this.version = version;
        }
        public String version() {
            return version;
        }
    }
    public static final int MAX_SOURCE_CHARS = 100_000;
    private static final int MAX_UNIT_CHARS = 1500;
    private final Policy policy;
    public SentenceSegmenter() {
        this(Policy.LEGACY_V1);
    }
    public SentenceSegmenter(Policy policy) {
        this.policy = java.util.Objects.requireNonNull(policy);
    }

    public SourceEpisode segment(EpisodeKey key, String title, List<String> paragraphs, String previous, String next) {
        return segment(key, title, paragraphs, previous, next, List.of());
    }

    /**
     * 원문 문단과 읽기 표기를 같은 규칙으로 분절하고 동일 입력에서 재현되는 회차 버전을 만든다.
     * @param key 원문을 구분하는 플랫폼·작품·회차 키
     * @param title 회차 제목
     * @param paragraphs 문서 순서의 원문 문단
     * @param previous 이전 회차 ID
     * @param next 다음 회차 ID
     * @param ruby 문단별 UTF-16 위치에 연결한 읽기 표기. 없으면 빈 목록
     * @return 원문과 루비를 보존한 분절 회차
     * @throws NovelProblem 문단 크기, 읽기 위치 또는 전체 조각 수가 계약을 벗어날 때
     */
    public SourceEpisode segment(EpisodeKey key, String title, List<String> paragraphs, String previous, String next,
            List<List<SourceEpisode.RubyToken>> ruby) {
        // 길이 표시는 프레임을 포함해 모호한 결합에 의한 revision 충돌을 피한다.
        if (paragraphs == null || paragraphs.isEmpty() || paragraphs.size() > 3000
                || paragraphs.stream().anyMatch(p -> p == null)
                || paragraphs.stream().mapToInt(String::length).sum() > MAX_SOURCE_CHARS) {
            throw new NovelProblem("SOURCE_SIZE_INVALID", 413);
        }
        // 크기를 제한한 원문을 순서와 길이까지 포함해 기록해야 서로 다른 문단 결합을 다른 버전으로 구별할 수 있다.
        StringBuilder identity = new StringBuilder(key.value()).append('|').append(policy.version());
        for (String paragraph : paragraphs) {
            identity.append('|').append(paragraph.length()).append(':').append(paragraph);
        }

        // 루비는 같은 문단 좌표의 원문과 일치해야 한다. 검증한 읽기만 원문 버전에 포함한다.
        if (!ruby.isEmpty()) {
            if (ruby.size() != paragraphs.size()) {
                throw new NovelProblem("SOURCE_RUBY_INVALID", 422);
            }
            for (int p = 0; p < ruby.size(); p++) {
                int previousEnd = 0;
                for (SourceEpisode.RubyToken token : ruby.get(p)) {
                    if (token.startOffset() < previousEnd
                            || token.endOffset() <= token.startOffset()
                            || token.endOffset() > paragraphs.get(p).length()
                            || token.text().length() > MAX_UNIT_CHARS
                            || token.reading().length() > 500
                            || !paragraphs.get(p)
                                    .substring(token.startOffset(), token.endOffset())
                                    .equals(token.text())) {
                        throw new NovelProblem("SOURCE_RUBY_INVALID", 422);
                    }
                    previousEnd = token.endOffset();
                    identity.append('|')
                            .append(p)
                            .append(':')
                            .append(token.startOffset())
                            .append(':')
                            .append(token.endOffset())
                            .append(':')
                            .append(token.reading().length())
                            .append(':')
                            .append(token.reading());
                }
            }
        }

        // 원문과 읽기 정책을 모두 고정한 뒤 버전을 만들고, 그 버전을 각 문단과 조각 ID의 기반으로 사용한다.
        String revision = hash(identity.toString());
        List<SourceEpisode.Segment> segments = new ArrayList<>();

        // 원문을 substring으로 분리하여 공백, 빈 문단, 대사 닫힘 문자를 모두 보존한다.
        for (int p = 0; p < paragraphs.size(); p++) {
            String paragraph = paragraphs.get(p);
            String paragraphId = revision.substring(0, 16) + "-p" + p;
            int start = 0;
            do {
                int end = boundary(paragraph, start);
                // 기본 분절 경계가 루비의 원문 범위 안에 있으면 단어가 잘리지 않도록 끝점까지 확장한다.
                List<SourceEpisode.RubyToken> annotations = ruby.isEmpty() ? List.of() : ruby.get(p);
                for (SourceEpisode.RubyToken token : annotations) {
                    if (token.startOffset() < end && token.endOffset() > end) {
                        end = token.endOffset();
                    }
                }

                // 최종 경계대로 원문을 자르고 읽기 위치를 문단 좌표에서 조각 좌표로 변환한다.
                String text = paragraph.substring(start, end);
                List<SourceEpisode.RubyToken> tokens = new ArrayList<>();
                for (SourceEpisode.RubyToken token : annotations) {
                    if (token.startOffset() >= start && token.endOffset() <= end) {
                        tokens.add(new SourceEpisode.RubyToken(
                                token.startOffset() - start, token.endOffset() - start, token.text(), token.reading()));
                    }
                }
                segments.add(new SourceEpisode.Segment(
                        paragraphId + "-s" + start, paragraphId, segments.size(), p, start, end, text, text, tokens));
                if (segments.size() > 3000)
                    throw new NovelProblem("SOURCE_SEGMENTS_EXCEEDED", 413);
                start = end;
            } while (start < paragraph.length());
        }
        if (segments.size() > 3000) {
            throw new NovelProblem("SOURCE_SEGMENTS_EXCEEDED", 413);
        }
        return new SourceEpisode(revision, policy.version(), title, previous, next, segments);
    }

    // 문단 내 다음 조각의 끝을 선택한다. 최대 길이 안에서 대체 문자 쌍과 선택한 인용 정책을 보존한다.
    private int boundary(String text, int start) {
        int limit = Math.min(text.length(), start + MAX_UNIT_CHARS);
        if (limit < text.length() && Character.isHighSurrogate(text.charAt(limit - 1))) {
            limit--;
        }

        // 안전한 길이 상한을 구한 뒤 정책별로 실제 분절 경계를 선택한다.
        if (policy == Policy.QUOTE_V2)
            return quotedBoundary(text, start, limit);
        for (int i = start; i < limit; i++) {
            char ch = text.charAt(i);
            if ("。！？!?\n".indexOf(ch) < 0) {
                continue;
            }
            int end = i + 1;
            while (end < limit && "。！？!?」』）】〕〉》”’\"".indexOf(text.charAt(end)) >= 0) {
                end++;
            }
            return end;
        }
        return limit;
    }

    // 문단의 인용 상태를 복원해 지정 범위에서 최상위의 문장이나 연속 대사 경계를 찾는다.
    private int quotedBoundary(String text, int start, int limit) {
        // 앞선 강제 분절이 인용 중간에 있을 수 있으므로 문단 시작부터 닫힘 상태를 다시 만든다.
        // 최상위에서 대사가 연이어 나오는 경우만 별도 단위로 나눈다.
        var closings = new java.util.ArrayDeque<Character>();
        for (int i = 0; i < limit; i++) {
            char ch = text.charAt(i);
            char close = switch (ch) {
                case '「' -> '」';
                case '『' -> '』';
                case '“' -> '”';
                case '‘' -> '’';
                default -> 0;
            };
            if (close != 0) {
                closings.push(close);
                continue;
            }
            boolean closedQuote = !closings.isEmpty() && closings.peek() == ch;
            if (closedQuote)
                closings.pop();

            // 현재 조각 시작 전의 문자는 인용 상태에만 반영한다. 아직 열린 인용 내부에서는 경계를 만들지 않는다.
            if (i < start || !closings.isEmpty())
                continue;

            // 인용 뒤에 새 대사가 오는 경우에만 인용 끝에서 끊어 조사나 서술을 앞 조각과 함께 보존한다.
            if (closedQuote) {
                int next = i + 1;
                while (next < text.length() && Character.isWhitespace(text.charAt(next)))
                    next++;
                if (next < text.length() && "「『“‘".indexOf(text.charAt(next)) >= 0)
                    return i + 1;
            }
            if ("。！？!?\n".indexOf(ch) < 0)
                continue;
            int end = i + 1;
            while (end < limit && "。！？!?）】〕〉》".indexOf(text.charAt(end)) >= 0)
                end++;
            return end;
        }
        return limit;
    }

    public static String hash(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA256_UNAVAILABLE");
        }
    }
}
