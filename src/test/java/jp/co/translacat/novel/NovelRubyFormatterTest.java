package jp.co.translacat.novel;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.infrastructure.japanese.FuriganaProcessor;
import jp.co.translacat.infrastructure.japanese.KuromojiFuriganaProcessor;
import jp.co.translacat.infrastructure.japanese.SudachiFuriganaProcessor;
import jp.co.translacat.domain.novel.episode.dto.EpisodeResponseDto;
import jp.co.translacat.domain.novel.episode.model.EpisodeContentContext;
import jp.co.translacat.domain.novel.episode.model.EpisodePagerContext;
import jp.co.translacat.domain.novel.novel.dto.NovelResponseDto;
import jp.co.translacat.domain.novel.novel.model.RawEpisodeContext;
import jp.co.translacat.domain.novel.translation.model.TranslationUnit;
import jp.co.translacat.novel.application.ReaderSnapshot;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.SentenceSegmenter;
import jp.co.translacat.novel.domain.SourceEpisode;
import jp.co.translacat.novel.infrastructure.japanese.NovelRubyFormatter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class NovelRubyFormatterTest {
    private static NovelRubyFormatter formatter;

    // 표시 결과를 확인할 테스트에서 실제 Sudachi 사전과 보조 처리기를 한 번만 준비한다.
    @BeforeAll
    static void prepareDictionary() throws IOException {
        // 준비: 배포와 같은 Sudachi 사전으로 응답 전용 표기를 만든다.
        var sudachi = new SudachiFuriganaProcessor();
        ReflectionTestUtils.setField(sudachi, "dictPath", "src/main/resources/system_full.dic");
        sudachi.init();
        // 사전 초기화가 끝난 뒤 공유 표시 처리기를 구성한다.
        formatter = new NovelRubyFormatter(new FuriganaProcessor(new KuromojiFuriganaProcessor(), sudachi));
    }

    // 지정한 출처 읽기가 우선하고 지정하지 않은 구간은 사전에서 채우며 루비 마크업도 같은 자리에 보강된다.
    @Test
    void sudachiFillsMissingReadingsAndPreservesAuthoredRuby() {
        // 준비: 소설 원문에 확정 발음 한 개와 발음 없는 한자가 공존한다.
        String source = "遥と猫が歩く。";
        var authored = List.of(new SourceEpisode.RubyToken(0, 1, "遥", "はるか"));

        // 실행: FE 계약에 맞는 UTF-16 offset 토큰과 ruby 표시값을 각각 생성한다.
        var tokens = formatter.tokens(source, authored);
        String markup = formatter.markup(source);

        // 검증: 원문 발음은 덮어쓰지 않고, 나머지는 Sudachi로 채운다.
        assertThat(tokens.getFirst()).isEqualTo(authored.getFirst());

        // 원래 읽기 보존을 확인한 뒤 사전에 의해 보충된 다른 단어의 표시를 확인한다.
        assertThat(tokens).anySatisfy(token -> {
            assertThat(token.text()).isEqualTo("猫");
            assertThat(token.reading()).isEqualTo("ねこ");
        });
        assertThat(markup).contains("<ruby>猫<rt>ねこ</rt></ruby>");
    }

    // 원문의 태그처럼 보이는 글자는 이스케이프하며 실제 한자의 읽기 좌표는 입력 원문을 가리켜야 한다.
    @Test
    void sourceMarkupLikeCharactersStayLiteralAndOffsetsMatchOriginalText() {
        // 준비: 외부 소설 제목/본문의 태그처럼 보이는 문자열도 원문 텍스트다.
        String source = "<ruby>猫</ruby> & 猫😀";

        // 실행
        var tokens = formatter.tokens(source, List.of());
        // 토큰 기반 표시와 HTML 표시를 둘 다 생성해 각 표현의 안전한 변환을 확인한다.
        String markup = formatter.markup(source);

        // 검증: 텍스트를 태그로 신뢰하지 않고 발음 위치는 원문과 일치한다.
        assertThat(tokens).hasSize(2);
        assertThat(tokens).allSatisfy(
                token -> assertThat(source.substring(token.startOffset(), token.endOffset())).isEqualTo(token.text()));
        assertThat(markup).contains("&lt;ruby&gt;").contains("&lt;/ruby&gt; &amp; ");
    }

    // 리더는 원문 버전·번역 진행과 본문 좌표를 유지하며 응답에 읽기 정보만 추가한다.
    @Test
    void readerResponseAddsRubyWithoutChangingRevisionOrTranslationState() {
        // 준비: 저장된 원문에는 출처 발음이 없고 아직 번역도 없다.
        var key = new EpisodeKey("syosetu", "n123aa", "1");
        var source = new SentenceSegmenter().segment(key, "猫の旅", List.of("猫が歩く。"), null, null);
        var stored = ReaderSnapshot.of(key, source, null);

        // 실행: 요청 응답에서만 Sudachi 읽기 토큰을 생성한다.
        var displayed = stored.withRuby(formatter);

        // 검증: FE offset 계약과 원문 revision, 유료 작업 상태는 유지된다.
        assertThat(displayed.revision()).isEqualTo(stored.revision());
        assertThat(displayed.state()).isEqualTo("SOURCE_READY");
        assertThat(displayed.title().rawJa()).isEqualTo("猫の旅");
        assertThat(displayed.title().ja()).contains("<ruby>猫<rt>ねこ</rt></ruby>");
        assertThat(displayed.segments().getFirst().plainJa()).isEqualTo("猫が歩く。");
        assertThat(displayed.segments().getFirst().rubyTokens()).anySatisfy(token -> {
            assertThat(token.text()).isEqualTo("猫");
            assertThat(token.reading()).isEqualTo("ねこ");
        });

        // 내부 응답 구조를 비교한 다음 외부로 직렬화된 필드 이름과 읽기 값을 확인한다.
        var response = new ObjectMapper().valueToTree(displayed);
        assertThat(response.at("/title/ja").asText()).contains("<ruby>猫<rt>ねこ</rt></ruby>");
        assertThat(response.at("/segments/0/rubyTokens/0/text").asText()).isEqualTo("猫");
        assertThat(response.at("/segments/0/rubyTokens/0/reading").asText()).isEqualTo("ねこ");
        assertThat(response.at("/segments/0/plainJa").asText()).isEqualTo("猫が歩く。");
    }

    // 기존 조회 응답의 평문 일본어 제목·본문에 읽기를 보강하고 이미 저장된 한국어와 평문 원문을 보존한다.
    @Test
    void legacyEpisodeListAndContentsRecoverRubyFromPreviouslyPlainJa() {
        // 준비: 이미 저장된 ja 표시값은 평문이고 한국어 번역은 정상이다.
        var title = TranslationUnit.of("猫の旅", "猫の旅", "고양이의 여행");
        var entry = RawEpisodeContext.builder().sequence(1).identifier("1").title(title).build();
        var paragraph = EpisodeContentContext.builder()
                                .sequence(1)
                                .content(TranslationUnit.of("猫が歩く。", "猫が歩く。", "고양이가 걷는다."))
                                .build();

        // 실행: 목록과 구형 본문 응답에만 Sudachi 표시값을 복원한다.
        var listed = NovelResponseDto.of(entry, formatter);
        // 목차 요약과 회차 본문 두 기존 응답에서 각각 표시값을 구성한다.
        var episode = EpisodeResponseDto.of(EpisodePagerContext.empty(), title, List.of(paragraph), formatter);

        // 검증: 이전 객체와 한국어, 원문은 그대로 두고 ja만 ruby가 된다.
        assertThat(title.getJa()).isEqualTo("猫の旅");
        assertThat(listed.getTitle().getRawJa()).isEqualTo("猫の旅");
        assertThat(listed.getTitle().getKo()).isEqualTo("고양이의 여행");
        assertThat(listed.getTitle().getJa()).contains("<ruby>猫<rt>ねこ</rt></ruby>");
        assertThat(episode.getContents().getFirst().getRawJa()).isEqualTo("猫が歩く。");
        assertThat(episode.getContents().getFirst().getKo()).isEqualTo("고양이가 걷는다.");
        assertThat(episode.getContents().getFirst().getJa()).contains("<ruby>猫<rt>ねこ</rt></ruby>");
    }

    // 원문에서 짧은 항목과 긴 항목이 겹치면 긴 사용자 사전 항목에 해당하는 읽기 하나를 선택한다.
    @Test
    void longerDictionaryEntryTakesPrecedenceOverOverlappingShorterEntry() throws IOException {
        // 준비: 짧은 사용자 단어와 긴 사용자 단어가 같은 원문을 공유한다.
        var sudachi = new SudachiFuriganaProcessor();
        ReflectionTestUtils.setField(sudachi, "dictPath", "src/main/resources/system_full.dic");
        sudachi.init();
        var processor = new FuriganaProcessor(new KuromojiFuriganaProcessor(), sudachi);
        var dictionary = new LinkedHashMap<String, String>();
        dictionary.put("人生", "じんせい");
        dictionary.put("人", "ひと");

        // 겹치는 두 표기를 모두 같은 사전 버전에 넣고 이후 결과에서 우선순위를 확인한다.
        processor.syncCachedDict(dictionary);

        // 실행: 신규 reader와 목록에서 공용으로 사용하는 ruby 생성 경로를 호출한다.
        var result = new NovelRubyFormatter(processor).tokens("人生");

        // 검증: 짧은 일치가 긴 사전 항목을 가로채지 않는다.
        assertThat(result).hasSize(1);
        assertThat(result.getFirst().text()).isEqualTo("人生");
        assertThat(result.getFirst().reading()).isEqualTo("じんせい");
    }

    // 사전의 읽기를 등록한 뒤 같은 문장을 요청하면 기존 표시 캐시 대신 새 읽기가 반영돼야 한다.
    @Test
    void registeredReadingInvalidatesPreviouslyGeneratedReaderRuby() throws IOException {
        // 준비: 첫 GET이 Sudachi 기본 발음을 캐시에 넣은 상태다.
        var sudachi = new SudachiFuriganaProcessor();
        ReflectionTestUtils.setField(sudachi, "dictPath", "src/main/resources/system_full.dic");
        sudachi.init();
        var processor = new FuriganaProcessor(new KuromojiFuriganaProcessor(), sudachi);
        var ruby = new NovelRubyFormatter(processor);
        var original = ruby.tokens("猫");

        // 실행: 사전 등록 후 같은 원문을 새 GET에서 다시 표시한다.
        processor.syncCachedDict(Map.of("猫", "まお"));
        // 최초 읽기가 캐시에 있는 상태에서 같은 공개 원문을 요청해 버전 변경을 확인한다.
        var refreshed = ruby.tokens("猫");

        // 검증: 기존 응답 캐시가 사용자 발음을 가리지 않는다.
        assertThat(original).hasSize(1);
        assertThat(original.getFirst().reading()).isEqualTo("ねこ");
        assertThat(refreshed).hasSize(1);
        assertThat(refreshed.getFirst().reading()).isEqualTo("まお");
        assertThat(ruby.markup("猫")).isEqualTo("<ruby>猫<rt>まお</rt></ruby>");
    }
}
