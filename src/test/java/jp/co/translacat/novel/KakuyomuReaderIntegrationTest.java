package jp.co.translacat.novel;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.infrastructure.japanese.FuriganaProcessor;
import jp.co.translacat.infrastructure.scraping.kakuyomu.parser.KakuyomuParser;
import jp.co.translacat.novel.application.*;
import jp.co.translacat.novel.domain.*;
import jp.co.translacat.novel.infrastructure.japanese.NovelRubyFormatter;
import jp.co.translacat.novel.infrastructure.persistence.NovelStore;
import jp.co.translacat.novel.infrastructure.source.KakuyomuSourceAdapter;
import jp.co.translacat.novel.infrastructure.source.NovelSourceRouter;
import jp.co.translacat.novel.infrastructure.source.SyosyetuSourceAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class KakuyomuReaderIntegrationTest {
    private static final String WORK = "11054822662896759076";
    private static final String EPISODE = "11054822662896857470";
    private final EpisodeKey key = new EpisodeKey("kakuyomu", WORK, EPISODE);

    // 문자열 기반 카쿠요무 ID는 그대로 받으며 소설가가 되자 별칭과 단편 ID는 이전 방식으로 라우팅한다.
    @Test
    void opaqueIdsAndRoutingPreserveExistingSyosetuIdentity() {
        // 준비
        var syosetu = mock(SyosyetuSourceAdapter.class);
        var kakuyomu = mock(KakuyomuSourceAdapter.class);
        var router = new NovelSourceRouter(syosetu, kakuyomu);
        var legacy = new EpisodeKey("syosetu", "N123AA", "0");

        // 각 플랫폼 키로 조회한 다음 올바른 수집기가 한 번씩 호출됐는지 확인한다.
        router.fetch(key);
        router.fetch(legacy);

        // 검증: 식별자를 숫자나 순번으로 바꾸지 않고 기존 별칭/단편 키도 그대로다.
        assertThat(key.value()).isEqualTo("kakuyomu:" + WORK + ":" + EPISODE);
        assertThat(key.sourceUrl()).isEqualTo("https://kakuyomu.jp/works/" + WORK + "/episodes/" + EPISODE);
        assertThat(legacy.value()).isEqualTo("syosyetu:n123aa:short");
        assertThat(legacy.sourceUrl()).isEqualTo("https://ncode.syosetu.com/n123aa/");
        verify(kakuyomu).fetch(key);
        verify(syosetu).fetch(legacy);
        assertThatThrownBy(() -> new EpisodeKey("kakuyomu", WORK, "short")).hasMessage("EPISODE_ID_INVALID");
        assertThatThrownBy(() -> new EpisodeKey("syosetu", WORK, EPISODE)).hasMessage("EPISODE_ID_INVALID");
    }

    // 파싱한 카쿠요무 회차가 언어별 작업·계정별 조회와 공유 진행을 유지하고 사전 등록은 화면 읽기만 변경하는지 검사한다.
    @ParameterizedTest
    @ValueSource(strings = {"ko", "en"})
    void parsedKakuyomuUsesProgressiveSharedDatabasePipelineAndDictionaryRevision(String target) throws Exception {
        // 준비: 실제 수집기 parser → 문장/revision → JDBC 저장소와 두 계정의 공통 번역 경로다.
        var sourcePort = new KakuyomuSourceAdapter(new KakuyomuParser(), NovelExecutionSettings.baseline());
        SourceEpisode source = sourcePort.parse(key, """
                <html><head><link rel="canonical" href="https://kakuyomu.jp/works/11054822662896759076/episodes/11054822662896857470"></head>
                <body><p class="widget-episodeTitle">猫の旅</p><div class="widget-episodeBody">
                <p>猫が来た。</p><p><ruby>遥<rt>はるか</rt></ruby>は笑った。</p></div></body></html>
                """);

        // 동일 원문을 실제 격리 저장소에 고정한 뒤 단계별 모델 응답을 제어한다.
        var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("novel-embedded-h2.sql")).execute(data);
        var jdbc = new JdbcTemplate(data);
        var store = new NovelStore(jdbc, new DataSourceTransactionManager(data), new ObjectMapper());
        store.saveSource(key, source, System.currentTimeMillis());
        var revision = new AtomicLong();
        var processor = mock(FuriganaProcessor.class);
        when(processor.dictionaryRevision()).thenAnswer(ignored -> revision.get());
        when(processor.convertToRuby(anyString()))
                .thenAnswer(call
                        -> ((String) call.getArgument(0))
                                .replace("猫",
                                        "<ruby>猫<rt>" + (revision.get() == 0 ? "ねこ" : "ねこせんせい")
                                                + "</rt></ruby>"));
        var formatter = new NovelRubyFormatter(processor);
        var ai = new ControlledAi();
        var query =
                new NovelQueryService(store, ignored -> source, ai, 600, NovelExecutionSettings.baseline(), formatter);

        var commands = new NovelCommandService(store, query, ai, 10_000);
        try {
            // 실행: 계정 A의 첫 완성 문장이 저장된 동안 B도 같은 실행을 구독한다.
            var first = commands.start(key, 71, source.revision(), "first-" + target, false, target);
            assertThat(ai.prefix.await(5, TimeUnit.SECONDS)).isTrue();
            var second = commands.start(key, 72, source.revision(), "second-" + target, false, target);
            var displayed = query.status(key, 72, second.jobId());
            assertThat(displayed.completedSegments()).isEqualTo(1);
            assertThat(displayed.durableComplete()).isFalse();
            assertThat(displayed.pagerInfo().indexUrl()).isEqualTo(key.indexUrl());

            // 첫 조각 이후 두 번째 계정의 진행을 확인한 뒤 공급자 대역을 풀어 완료와 다음 계정의 재사용을 검증한다.
            ai.release.countDown();
            var completed = await(query, second.jobId(), 72);
            var reused = query.reader(key, 73, target);

            // 검증: 원본/ID·권한·완료 판정을 유지하고 다른 계정 조회는 추가 AI 없이 저장본을 쓴다.
            assertThat(completed.durableComplete()).isTrue();
            assertThat(reused.durableComplete()).isTrue();
            assertThat(reused.jobId()).isNotEqualTo(first.jobId()).isNotEqualTo(second.jobId());
            assertThat(reused.segments())
                    .extracting(ReaderSnapshot.Segment::translatedText)
                    .containsExactly(target + "-0", target + "-1");
            assertThat(ai.calls).hasValue(1);
            assertThat(store.byId(key, reused.jobId(), 73).providerCalls()).isZero();
            assertThatThrownBy(() -> query.status(key, 73, first.jobId())).hasMessage("JOB_NOT_FOUND");

            // 실행·검증: 사전 revision 변경은 화면 발음만 갱신하고 저장 원문/번역/캐시를 보존한다.
            revision.incrementAndGet();
            var dictionaryUpdated = query.reader(key, 73, target);
            assertThat(dictionaryUpdated.segments().getFirst().rubyTokens())
                    .anySatisfy(token -> assertThat(token.reading()).isEqualTo("ねこせんせい"));
            assertThat(dictionaryUpdated.segments().get(1).rubyTokens())
                    .anySatisfy(token -> assertThat(token.reading()).isEqualTo("はるか"));
            assertThat(dictionaryUpdated.revision()).isEqualTo(source.revision());
            assertThat(ai.calls).hasValue(1);
        } finally {
            ai.release.countDown();
            // 검증 실패 시에도 대역을 풀고 이후 실행기가 테스트 밖에서 동작하지 않게 닫는다.
            commands.close();
        }
    }

    // 정해진 시간 동안 해당 계정의 작업을 폴링한다. 내구적인 완료 상태에서만 결과를 반환한다.
    private ReaderSnapshot await(NovelQueryService query, String job, long actor) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        ReaderSnapshot result;
        do {
            result = query.status(key, actor, job);
            if (result.durableComplete())
                return result;
            // 완료 전에는 잠시 쉬어 실제 검증용 작업의 저장을 방해하지 않게 한다.
            Thread.sleep(10);
        } while (System.nanoTime() < end);
        assertThat(result.durableComplete()).isTrue();
        return result;
    }

    private static class ControlledAi implements NovelPorts.Ai {
        final AtomicInteger calls = new AtomicInteger();
        final CountDownLatch prefix = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        public String model() {
            return "controlled-openai-port";
        }
        public String speechModel() {
            return "controlled-speech";
        }
        public boolean progressiveAEnabled() {
            return true;
        }
        public NovelPorts.Translation translate(
                String trace, List<SourceEpisode.Segment> items, List<String> context, long left) {
            throw new AssertionError("Use the target-aware progressive contract");
        }
        // 요청 언어의 조각을 순차 발행한다. 첫 조각 뒤에는 다른 계정의 구독을 검증할 때까지 기다린다.
        public NovelPorts.Translation translateProgressive(String trace, String call, List<SourceEpisode.Segment> items,
                List<String> context, Map<String, String> glossary, long left, TranslationOptions.ResponseShape shape,
                TranslationOptions.ValidationPolicy validation, TranslationOptions.AnnotationPolicy annotation,
                BiConsumer<SourceEpisode.Segment, String> sentence, BiConsumer<SourceEpisode.Segment, String> failure,
                String target) {
            calls.incrementAndGet();
            var results = new LinkedHashMap<String, String>();
            for (var item : items) {
                results.put(item.id(), target + "-" + item.order());
                sentence.accept(item, results.get(item.id()));
                // 초기 저장값을 관측할 수 있게 첫 이벤트가 도착한 뒤에만 테스트와 동기화한다.
                if (item.order() == 0) {
                    prefix.countDown();
                    try {
                        assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(interrupted);
                    }
                }
            }
            return new NovelPorts.Translation(results, "OPENAI", model(), 10, 10);
        }
        public NovelPorts.Speech synthesize(String request, String text, String language, long left) {
            throw new AssertionError("Reader/translation/dictionary operations must not synthesize audio");
        }
    }
}
