package jp.co.translacat.novel;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.novel.application.*;
import jp.co.translacat.novel.domain.*;
import jp.co.translacat.novel.infrastructure.persistence.CatalogStore;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CatalogSharedCacheTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final NovelExecutionSettings settings = NovelExecutionSettings.baseline();
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager transactions;
    private CatalogStore store;
    private NovelRepository novels;
    private FairAiScheduler scheduler;

    // 테스트별 MySQL 호환 H2에 목록 스키마를 먼저 적재하고, 트랜잭션 저장소와 빈 용어집 스텁을 같은 작업 경로에 연결한다.
    @BeforeEach
    void setup() {
        var data = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("novel-catalog-h2.sql")).execute(data);
        jdbc = new JdbcTemplate(data);
        transactions = new DataSourceTransactionManager(data);
        store = new CatalogStore(jdbc, mapper, transactions);

        // 저장소 구성을 마친 뒤 호출자가 사용할 용어집과 스케줄러를 준비한다.
        novels = mock(NovelRepository.class);
        when(novels.glossary(any(), anyLong(), anyString()))
                .thenReturn(new NovelRepository.Glossary("empty-v1", Map.of(), "ko"));
        scheduler = new FairAiScheduler(4, 256);
    }

    // 목록 테스트가 사용한 백그라운드 스케줄러를 테스트 종료 시 닫는다.
    @AfterEach
    void close() {
        scheduler.close();
    }

    // 동일 번역을 구독하는 두 계정 중 한쪽을 취소해도 다른 계정은 완료되고 조회·취소·재시도는 소유권을 지키는지 검증한다.
    @Test
    void concurrentAccountsShareOneClaimButKeepSnapshotAndCancelAuthorization() throws Exception {
        // 준비: 서로 다른 저장소 인스턴스가 같은 DB의 번역을 요청한다.
        var ai = new RecordingAi("model");
        ai.entered = new CountDownLatch(1);
        ai.release = new CountDownLatch(1);
        var firstCommands = commands(store, ai);
        var otherStore = new CatalogStore(jdbc, mapper, transactions);
        var secondCommands = commands(otherStore, ai);
        var request = request("same-request", "ko", card("猫"));
        when(novels.glossary(any(), eq(2L), anyString()))
                .thenReturn(new NovelRepository.Glossary("different-history-same-terms", Map.of(), "ko"));

        // 실행: 첫 요청이 실행 중일 때 다른 계정이 같은 번역을 구독하고 첫 계정만 취소한다.
        String first = firstCommands.start(1, "syosetu", request, "trace-first");
        assertThat(ai.entered.await(3, TimeUnit.SECONDS)).isTrue();
        String second = secondCommands.start(2, "syosetu", request, "trace-second");
        firstCommands.cancel(1, first);
        assertThatThrownBy(() -> secondCommands.cancel(1, second)).hasMessage("CATALOG_NOT_FOUND");
        assertThatThrownBy(() -> store.snapshot(1, second)).hasMessage("CATALOG_NOT_FOUND");
        assertThatThrownBy(() -> secondCommands.retry(1, second, "n1a", "other-retry")).hasMessage("CATALOG_NOT_FOUND");
        ai.release.countDown();
        awaitReady(2, second);

        // 검증: 계정별 목록은 분리되고 한 구독의 취소가 다른 계정의 작업을 중단하지 않는다.
        assertThat(first).isNotEqualTo(second);
        assertThat(store.snapshot(1, first).state()).isEqualTo("CANCELLED");
        assertThat(otherStore.snapshot(2, second).state()).isEqualTo("SUCCEEDED");
        assertThat(ai.calls.get()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM novel_catalog_translation", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT attempt_count FROM novel_catalog_translation", Integer.class))
                .isEqualTo(1);
    }

    // 한 공통 키를 두 저장소가 동시에 생성할 때 스냅샷은 둘, 번역 행과 provider 호출은 하나가 되는지 검증한다.
    @Test
    void simultaneousFirstRequestsUseOneSharedRowAcrossStoreInstances() throws Exception {
        // 준비: 공통 키가 아직 없는 상태에서 두 계정이 동시에 목록을 만든다.
        var ai = new RecordingAi("model");
        var firstCommands = commands(store, ai);
        var secondCommands = commands(new CatalogStore(jdbc, mapper, transactions), ai);
        var start = new CountDownLatch(1);
        var request = request("parallel-first", "ko", card("猫"));

        // 실행: 서로 다른 프로세스에 해당하는 저장소 인스턴스를 같은 시점에 진입시킨다.
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> {
                start.await();
                return firstCommands.start(1, "syosetu", request, "trace-first");
            });
            var second = threads.submit(() -> {
                start.await();
                return secondCommands.start(2, "syosetu", request, "trace-second");
            });

            // 두 호출을 등록한 뒤 동시에 풀어 기존 행 재사용과 최초 삽입 경합을 구분한다.
            start.countDown();
            String firstId = first.get(4, TimeUnit.SECONDS);
            String secondId = second.get(4, TimeUnit.SECONDS);
            awaitReady(1, firstId);
            awaitReady(2, secondId);
        }

        // 검증: PK 경합에도 목록은 둘 다 보존하고 유료 실행은 하나만 시작한다.
        assertThat(ai.calls.get()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM novel_catalog_translation", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM novel_catalog_snapshot", Integer.class)).isEqualTo(2);
    }

    // 과거 계정별 완료본을 첫 공유 조회에서 가져올 때 원래 행·비용 진단은 보존하고 공용 행은 새 요청 식별자를 쓰는지 검증한다.
    @Test
    void legacyReadyResultIsCopiedOnDemandWithoutDeletingOrRegeneratingIt() throws Exception {
        // 준비: 배포 전 계정 전용 키로 저장한 검증 완료 번역을 남긴다.
        var ai = new RecordingAi("model");
        var source = card("猫");
        seedLegacy("legacy", 7, source, "ko", policy(ai), Map.of(), translations(source, "기존 번역"));
        String preserved = jdbc.queryForObject(
                "SELECT result_json FROM novel_catalog_translation WHERE cache_key='legacy'", String.class);
        String privateDiagnostics = mapper.writeValueAsString(Map.of(
                "traceId", "private-provider-request", "inputTokens", 420, "outputTokens", 84, "estimatedUsd", 0.12));
        jdbc.update(
                "UPDATE novel_catalog_translation SET diagnostics_json=? WHERE cache_key='legacy'", privateDiagnostics);

        // 실행: 다른 계정의 첫 조회에서 공통 키를 만들고 다음 계정도 이를 읽는다.
        String first = commands(store, ai).start(8, "syosetu", request("first", "ko", source), "trace");
        awaitReady(8, first);
        String second = commands(store, ai).start(9, "syosetu", request("second", "ko", source), "trace");
        awaitReady(9, second);

        // 검증: 원래 행과 결과를 보존하며 두 요청 모두 저장된 번역을 사용한다.
        assertThat(ai.calls.get()).isZero();
        assertThat(store.snapshot(8, first).items().getFirst().cached()).isTrue();
        assertThat(store.snapshot(9, second).items().getFirst().title().ko()).isEqualTo("기존 번역 title");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM novel_catalog_translation", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                           "SELECT result_json FROM novel_catalog_translation WHERE cache_key='legacy'", String.class))
                .isEqualTo(preserved);
        assertThat(jdbc.queryForObject(
                           "SELECT actor_id FROM novel_catalog_translation WHERE cache_key='legacy'", Long.class))
                .isEqualTo(7L);
        assertThat(
                jdbc.queryForObject("SELECT diagnostics_json FROM novel_catalog_translation WHERE cache_key='legacy'",
                        String.class))
                .isEqualTo(privateDiagnostics);
        assertThat(mapper.readTree(jdbc.queryForObject(
                           "SELECT diagnostics_json FROM novel_catalog_translation WHERE cache_key<>'legacy'",
                           String.class)))
                .isEqualTo(mapper.valueToTree(Map.of("sharedCacheReuse", true)));
        assertThat(jdbc.queryForObject(
                           "SELECT trace_id FROM novel_catalog_translation WHERE cache_key<>'legacy'", String.class))
                .isEqualTo("trace");
    }

    // 원문 개정, 언어, 용어집, 모델 정책 중 하나만 바뀌어도 과거 READY 캐시에 적중하지 않는지 검증한다.
    @Test
    void sourceTargetGlossaryAndCurrentPolicyEachRemainPartOfSharedIdentity() throws Exception {
        // 준비: 과거 다른 계정의 번역은 원문·목표 언어·정책·용어집이 모두 같은 경우에만 유효하다.
        var ai = new RecordingAi("model");
        var source = card("猫");
        seedLegacy("legacy", 7, source, "ko", policy(ai), Map.of(), translations(source, "기존 번역"));
        when(novels.glossary(any(), eq(10L), anyString()))
                .thenReturn(new NovelRepository.Glossary("custom-v1", Map.of("猫", "냥이"), "ko"));

        // 실행: 하나씩 다른 identity로 요청하고 각각 새 결과가 저장될 때까지 기다린다.
        String glossary = commands(store, ai).start(10, "syosetu", request("glossary", "ko", source), "trace");
        awaitReady(10, glossary);
        String language = commands(store, ai).start(8, "syosetu", request("english", "en", source), "trace");
        awaitReady(8, language);
        String revised = commands(store, ai).start(8, "syosetu", request("revised", "ko", card("犬")), "trace");
        awaitReady(8, revised);
        var changedAi = new RecordingAi("different-model");
        String policy = commands(store, changedAi).start(8, "syosetu", request("policy", "ko", source), "trace");
        awaitReady(8, policy);

        // 검증: 개인 용어집 결과나 다른 정책의 번역이 기본 번역에 섞이지 않는다.
        assertThat(ai.calls.get()).isEqualTo(3);
        assertThat(changedAi.calls.get()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM novel_catalog_translation", Integer.class)).isEqualTo(5);
    }

    // 필수 필드가 빠진 과거 READY 행은 보존하고 공유 캐시용 정상 결과는 새 provider 호출로 생성하는지 검증한다.
    @Test
    void malformedLegacyReadyResultCannotBecomeASharedCacheHit() throws Exception {
        // 준비: READY라 표시됐지만 필드가 누락된 과거 결과는 재사용할 수 없다.
        var ai = new RecordingAi("model");
        var source = card("猫");
        seedLegacy("invalid", 7, source, "ko", policy(ai), Map.of(), Map.of("title", "누락된 결과"));

        // 다른 계정이 동일 조건으로 조회해 기존 행의 READY 표시만으로 재사용하는지 드러낸다.
        String id = commands(store, ai).start(8, "syosetu", request("repair-invalid", "ko", source), "trace");
        awaitReady(8, id);

        // 검증: 잘못된 과거 행은 그대로 보존하고 정상 AI 경로로 공통 결과를 새로 만든다.
        assertThat(ai.calls.get()).isEqualTo(1);
        assertThat(store.snapshot(8, id).items().getFirst().cached()).isFalse();
        assertThat(jdbc.queryForObject(
                           "SELECT result_json FROM novel_catalog_translation WHERE cache_key='invalid'", String.class))
                .isEqualTo(mapper.writeValueAsString(Map.of("title", "누락된 결과")));
    }

    // 깨진 JSON을 가진 과거 READY 행은 수정하지 않으면서 같은 요청에 정상 번역을 다시 생성하는지 검증한다.
    @Test
    void unserializableLegacyReadyValueIsPreservedAndExcludedFromReuse() throws Exception {
        // 준비: 직렬화가 깨진 과거 READY 행을 보존한다.
        var ai = new RecordingAi("model");
        var source = card("猫");
        seedLegacy("broken-json", 7, source, "ko", policy(ai), Map.of(), translations(source, "이전"));
        jdbc.update("UPDATE novel_catalog_translation SET result_json='{' WHERE cache_key='broken-json'");

        // 깨진 원본을 저장한 뒤 다른 계정에서 조회해야 읽기 오류에 대한 대체 경로를 검증할 수 있다.
        String id = commands(store, ai).start(8, "syosetu", request("broken", "ko", source), "trace");
        awaitReady(8, id);

        // 검증: 잘못된 값은 공유하지 않고 원행도 지우지 않는다.
        assertThat(ai.calls.get()).isEqualTo(1);
        assertThat(
                jdbc.queryForObject("SELECT result_json FROM novel_catalog_translation WHERE cache_key='broken-json'",
                        String.class))
                .isEqualTo("{");
    }

    // 지정한 목록 저장소와 합성 provider를 기존 소설 저장소·공용 스케줄러에 연결해 명령 서비스를 만든다.
    private CatalogCommandService commands(CatalogStore target, RecordingAi ai) {
        return new CatalogCommandService(target, novels, ai, settings, scheduler, mapper);
    }

    // 실행 옵션 fingerprint를 포함해 현재 목록 경로와 비교할 과거 캐시 정책 식별자를 만든다.
    private String policy(RecordingAi ai) {
        return "catalog-v1|" + settings.options(ai).fingerprint();
    }

    // 주어진 계정의 READY 행을 직접 심는다. 현재 캐시와 비교할 원문 개정은 필드 키를 정렬한 JSON으로 계산한다.
    private void seedLegacy(String key, long actor, CatalogModels.SourceCard source, String language, String policy,
            Map<String, String> glossary, Map<String, String> result) throws Exception {
        String revision = SentenceSegmenter.hash(mapper.writeValueAsString(new TreeMap<>(source.text())));

        // 정규화한 개정을 계산한 다음 과거 행의 원문, 용어집과 결과를 같은 행에 저장한다.
        jdbc.update(
                "INSERT INTO novel_catalog_translation(cache_key,actor_id,platform,work_id,source_revision,language,policy_identity,source_json,glossary_json,state,result_json,trace_id,diagnostics_json,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                key, actor, "syosyetu", source.identifier(), revision, language, policy,
                mapper.writeValueAsString(source), mapper.writeValueAsString(glossary), "READY",
                mapper.writeValueAsString(result), "legacy-trace", "{}", 1L);
    }

    // 지정한 계정의 스냅샷에서 READY 항목 하나를 최대 4초 동안 기다린다. 제한을 넘기면 단언 실패로 보고한다.
    private void awaitReady(long actor, String id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (store.snapshot(actor, id).ready() == 0 && System.nanoTime() < deadline)
            Thread.sleep(10);

        // 대기 종료 사유와 관계없이 마지막 상태를 검사해 시간 초과를 실패로 드러낸다.
        assertThat(store.snapshot(actor, id).ready()).isEqualTo(1);
    }

    // 목표 언어와 요청 키를 포함하고 원본 카드 하나만 가진 랭킹 요청을 만든다.
    private static CatalogModels.Start request(String key, String language, CatalogModels.SourceCard source) {
        return new CatalogModels.Start(new CatalogModels.Selector("RANKING", "daily", "0", null, 1, language), key,
                new CatalogModels.SourcePage(List.of(source), Map.of(), 0));
    }

    // 고정된 작품 ID에서 제목만 바꿔 원문 개정의 영향을 확인할 카드 fixture를 만든다.
    private static CatalogModels.SourceCard card(String title) {
        return new CatalogModels.SourceCard("n1a", 1, 0, title, "作者", "物語", "", "", false);
    }

    // 필드마다 합성 번역을 생성하되 빈 원문 필드는 공란으로 유지한다.
    private static Map<String, String> translations(CatalogModels.SourceCard source, String prefix) {
        Map<String, String> result = new HashMap<>();
        source.text().forEach((field, raw) -> result.put(field, raw.isBlank() ? "" : prefix + " " + field));
        return result;
    }

    private static class RecordingAi implements NovelPorts.Ai {
        private final String model;
        private final AtomicInteger calls = new AtomicInteger();
        private CountDownLatch entered;
        private CountDownLatch release;

        RecordingAi(String model) {
            this.model = model;
        }
        public String model() {
            return model;
        }
        public String speechModel() {
            return "speech-test";
        }
        public NovelPorts.Translation translate(
                String trace, List<SourceEpisode.Segment> items, List<String> context, long remaining) {
            throw new AssertionError("목표 언어가 명시돼야 한다");
        }
        /** 공유 호출을 기록하고 선택적으로 차단한 뒤 문장 ID별 합성 번역을 목표 언어로 돌려준다. */
        @Override
        public NovelPorts.Translation translate(String trace, String call, List<SourceEpisode.Segment> items,
                List<String> context, Map<String, String> glossary, long remaining,
                TranslationOptions.ResponseShape shape, TranslationOptions.ValidationPolicy validation,
                TranslationOptions.AnnotationPolicy annotation, String target) {
            // provider 진입을 알린 뒤 완료를 보류해 다른 계정이 같은 작업을 구독할 시간을 만든다.
            calls.incrementAndGet();
            if (entered != null)
                entered.countDown();
            if (release != null) {
                try {
                    assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException failure) {
                    throw new RuntimeException(failure);
                }
            }

            // 대기 해제 후 목표 언어와 문장 ID를 포함한 결과를 반환해 어떤 입력이 재사용됐는지 식별한다.
            Map<String, String> result = new HashMap<>();
            items.forEach(item -> result.put(item.id(), target + " 번역 " + item.id()));
            return new NovelPorts.Translation(result, "OPENAI", model(), 1, 1);
        }
        public NovelPorts.Speech synthesize(String id, String text, String language, long remaining) {
            throw new AssertionError("목록에서 음성을 생성하지 않는다");
        }
    }
}
