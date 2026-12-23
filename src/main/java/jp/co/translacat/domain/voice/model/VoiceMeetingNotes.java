package jp.co.translacat.domain.voice.model;

import jp.co.translacat.domain.voice.enums.VoiceChannel;

import java.util.List;

/** 議事録の入力・生成応答・公開応答を区別する。 */
public final class VoiceMeetingNotes {
    public static final int MAX_SEGMENTS = 2048;
    public static final int MAX_TEXT_CHARS = 120_000;

    private VoiceMeetingNotes() {}

    /** 保存しなかった終了済みセッションだけが、画面に残る発話を添付できる。 */
    public record Request(List<Source> segments) {}

    /** 話者名の代わりに音声入力を保持する。時刻が不明なときは null を許容する。 */
    public record Source(VoiceChannel channel, Long offsetMs, String sourceText, boolean uncertain) {}

    /** セッションが終了したかと、生成対象に含めた確定原文を保持する。 */
    public record Snapshot(String targetLanguage, boolean finalVersion, List<Source> segments) {}

    /** 内部 AI に渡す、セッション識別子を含まない入力。 */
    public record AiRequest(String targetLanguage, List<Source> segments) {}

    /** firstSegment は生成入力中の 1 始まりの番号。 */
    public record AiTopic(int firstSegment, String title, String detail) {}

    /** AI が整理した本文と各項目を保持する。 */
    public record AiResult(String overview, List<AiTopic> topics, List<String> decisions,
            List<String> followUps, List<String> openQuestions, List<String> uncertainties) {}

    /** 生成された番号を実際の確定発話時刻に置き換えた論点。 */
    public record Topic(Long offsetMs, String title, String detail) {}

    /** 要約の対象件数と、実際に反映した最後の確定発話時刻を返す。 */
    public record Result(boolean finalVersion, int segmentCount, Long throughOffsetMs, String overview,
            List<Topic> topics, List<String> decisions, List<String> followUps,
            List<String> openQuestions, List<String> uncertainties) {}
}
