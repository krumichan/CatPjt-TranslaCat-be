package jp.co.translacat.novel;

import jp.co.translacat.novel.domain.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

/** 独立 authored boundary fixtures; expected Korean translations are never inputs. */
class QuoteBoundaryTest {
    private final EpisodeKey key = new EpisodeKey("syosyetu", "n2604qf", "901");
    private SentenceSegmenter candidate() { return new SentenceSegmenter(SentenceSegmenter.Policy.QUOTE_V2); }

    @Test void completeUtterancesKeepInternalStopsAndSplitAdjacentSpeakers() {
        assertUnits("「まだ開いている。先に入ろう」「私は待つ」「では、あとで」",
                "「まだ開いている。先に入ろう」", "「私は待つ」", "「では、あとで」");
        assertUnits("「ここ？」「そこだよ！」「分かった」", "「ここ？」", "「そこだよ！」", "「分かった」");
    }
    // 인용 뒤 붙는 서술·부정과 내부 인용이 원래 문장에 남는 경계를 검증한다.
    @Test
    void quotedAttributionNegationAndNestedQuotesStayWithTheirSentence() {
        assertUnits("彼は「終わった。すべて」とは言わなかった。妹は黙った。",
                "彼は「終わった。すべて」とは言わなかった。", "妹は黙った。");
        assertUnits("「『帰る』と言った。覚えている？」と彼女は聞いた。「覚えている」と弟は答えた。",
                "「『帰る』と言った。覚えている？」と彼女は聞いた。", "「覚えている」と弟は答えた。");
        assertUnits("「そう」と言った。『違う』とは言わなかった。", "「そう」と言った。", "『違う』とは言わなかった。");
    }
    // 루비, 특수 공백과 보조 평면 문자가 있는 긴 인용도 정확한 원문으로 재구성되는지 확인한다.
    @Test
    void rubyOffsetsWhitespaceSurrogatesAndLongQuotesReconstructExactly() {
        String text = "「旅。明日」と答えた。\n　次へ😀。";
        var tokens = List.of(new SourceEpisode.RubyToken(1, 5, "旅。明日", "たびあす"));

        // 읽기 좌표와 빈 문단이 있는 입력을 먼저 분절해 보존 여부를 확인한다.
        var source = candidate().segment(key, "題", List.of(text, "\u00a0\ufeff"), null, null, List.of(tokens, List.of()));
        assertThat(source.segments().stream().filter(s -> s.paragraphIndex() == 0).map(SourceEpisode.Segment::plainJa).reduce("", String::concat)).isEqualTo(text);
        assertThat(source.segments().getFirst().rubyTokens()).containsExactly(tokens.getFirst());

        // 길이 제한에 걸리는 인용을 따로 준비해 상한과 문자 경계를 함께 검증한다.
        String longQuote = "「" + "😀。".repeat(900) + "終わり」次だ。";
        var longSource = candidate().segment(key, "", List.of(longQuote), null, null);
        assertThat(longSource.segments()
                           .stream()
                           .map(SourceEpisode.Segment::plainJa)
                           .reduce("", String::concat))
                .isEqualTo(longQuote);
        assertThat(longSource.segments()).allSatisfy(s -> {
            assertThat(s.plainJa().length()).isLessThanOrEqualTo(1500);
            assertThat(Character.isHighSurrogate(s.plainJa().charAt(s.plainJa().length() - 1))).isFalse();
            assertThat(Character.isLowSurrogate(s.plainJa().charAt(0))).isFalse();
        });
    }
    // 기본 분절 정책과 명시한 인용 정책의 원문 버전·번역 키가 섞이지 않아야 한다.
    @Test
    void oldDefaultIdentityAndCacheRemainSeparateFromTheOptInCandidate() {
        String text = "「まだ開いている。先に入ろう」「私は待つ」";
        var original = new SentenceSegmenter().segment(key, "", List.of(text), null, null);
        var candidate = candidate().segment(key, "", List.of(text), null, null);
        assertThat(original.segmentationVersion()).isEqualTo("ja-boundaries-v1");
        assertThat(original.revision()).isEqualTo(SentenceSegmenter.hash(key.value() + "|ja-boundaries-v1|" + text.length() + ":" + text));
        assertThat(original.segments().stream().map(SourceEpisode.Segment::plainJa)).containsExactly("「まだ開いている。", "先に入ろう」「私は待つ」");
        assertThat(candidate.segmentationVersion()).isEqualTo("ja-boundaries-v2-quotes");
        assertThat(candidate.revision()).isNotEqualTo(original.revision());

        // 원문 버전이 분리된 것을 확인한 뒤 두 정책의 저장 키와 잘못된 조합의 거부를 검사한다.
        var oldOptions = TranslationOptions.baseline("test|legacy|none|8192|standard");
        var newOptions = new TranslationOptions(0, 2, TranslationOptions.Strategy.LEGACY, TranslationOptions.Context.CURRENT,
                8192, oldOptions.profileIdentity(), oldOptions.responseShape(), SentenceSegmenter.Policy.QUOTE_V2);
        assertThat(oldOptions.fingerprint()).isNotEqualTo(newOptions.fingerprint());
        var policy = new TranslationPolicy();
        assertThat(policy.cacheKey(key, original, 1, "test", "empty-v1", oldOptions))
                .isNotEqualTo(policy.cacheKey(key, candidate, 1, "test", "empty-v1", newOptions));
        assertThatThrownBy(() -> new TranslationPlanner().plan(original, newOptions)).hasMessage("SOURCE_SEGMENTATION_POLICY_MISMATCH");
        assertThatThrownBy(() -> new TranslationPlanner().plan(candidate, oldOptions)).hasMessage("SOURCE_SEGMENTATION_POLICY_MISMATCH");
        assertThat(new TranslationPlanner().plan(candidate, newOptions).segmentationVersion()).isEqualTo(candidate.segmentationVersion());
    }
    // 닫히지 않은 긴 인용과 줄바꿈이 있는 원문도 손실 없이 제한 길이 안에서 처리해야 한다.
    @Test
    void unmatchedAndMultilineQuotesPreserveEverySourceCharacterWithinSafetyBounds() {
        String text = "　「閉じていない。\nそれでも続きを消さない。" + "文。".repeat(900);
        var source = candidate().segment(key, "", List.of(text, "最後。"), null, null);
        assertThat(source.segments().stream().filter(s -> s.paragraphIndex() == 0).map(SourceEpisode.Segment::plainJa).reduce("", String::concat)).isEqualTo(text);
        assertThat(source.segments()).allSatisfy(s -> assertThat(s.plainJa().length()).isLessThanOrEqualTo(1500));

        // 첫 문단과 길이 상한을 확인한 뒤 다음 문단은 별도 조각으로 남는지 검증한다.
        assertThat(source.segments().getLast().plainJa()).isEqualTo("最後。");
    }
    // 원문을 인용 분절로 실행해 예상 조각 순서와 원문 전체 복원이 동시에 맞는지 비교한다.
    private void assertUnits(String text, String... expected) {
        var source = candidate().segment(key, "", List.of(text), null, null);
        assertThat(source.segments().stream().map(SourceEpisode.Segment::plainJa)).containsExactly(expected);
        assertThat(String.join("", expected)).isEqualTo(text);
    }
}
