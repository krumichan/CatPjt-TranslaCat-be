package jp.co.translacat.novel;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.novel.application.*;
import jp.co.translacat.novel.domain.*;
import jp.co.translacat.novel.infrastructure.persistence.CatalogStore;
import jp.co.translacat.novel.infrastructure.persistence.NovelStore;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import static org.assertj.core.api.Assertions.*;

class CatalogProgressionTest {
    CatalogStore store;
    NovelStore novels;
    JdbcTemplate jdbc;
    DataSourceTransactionManager manager;
    ObjectMapper mapper = new ObjectMapper();
    FairAiScheduler scheduler;

    // 각 테스트가 별도의 카탈로그·소설 영속 저장소와 실행 슬롯을 확인할 수 있도록 격리 H2와 대기열을 구성한다.
    @BeforeEach
    void setup() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(
                new ClassPathResource("novel-embedded-h2.sql"), new ClassPathResource("novel-catalog-h2.sql"))
                .execute(ds);
        jdbc = new JdbcTemplate(ds);

        // 두 가지 스키마를 준비한 뒤 실행기에서 같은 트랜잭션 관리자로 저장 작업을 수행한다.
        manager = new DataSourceTransactionManager(ds);
        store = new CatalogStore(jdbc, mapper, manager);
        novels = new NovelStore(jdbc, manager, mapper);
        scheduler = new FairAiScheduler(4, 256);
    }
    @AfterEach
    void close() {
        scheduler.close();
    }

    // 동일 목록의 영어·한국어는 별도로 생성·저장하며 재시작과 검색어 변경 이후에도 완료된 영어 표현을 재사용해야 한다.
    @Test
    void englishCatalogHasItsOwnProviderTargetStoredResultAndGenericTextAfterRestart() throws Exception {
        // 준비: 실제 목록 orchestration과 저장소를 사용하되 언어별 결과를 구분하는 합성 AI를 둔다.
        AtomicInteger calls = new AtomicInteger();
        NovelPorts.Ai ai = new NovelPorts.Ai() {
            public String model() {
                return "test-openai";
            }
            public String speechModel() {
                return "test-speech";
            }
            public NovelPorts.Translation translate(
                    String trace, List<SourceEpisode.Segment> items, List<String> context, long remaining) {
                throw new AssertionError("명시 목표 언어를 잃으면 안 됩니다.");
            }
            @Override
            public NovelPorts.Translation translate(String trace, String call, List<SourceEpisode.Segment> items,
                    List<String> context, Map<String, String> glossary, long remaining,
                    TranslationOptions.ResponseShape shape, TranslationOptions.ValidationPolicy validation,
                    TranslationOptions.AnnotationPolicy annotation, String target) {
                // 단일 번역 대상 언어와 실제 호출 수를 함께 관측한다.
                calls.incrementAndGet();
                Map<String, String> translated = new HashMap<>();
                items.forEach(item
                        -> translated.put(
                                item.id(), target.equals("en") ? "English " + item.id() : "한국어 " + item.id()));
                return new NovelPorts.Translation(translated, "OPENAI", model(), 10, 10);
            }
            public NovelPorts.Speech synthesize(String id, String text, String language, long remaining) {
                throw new AssertionError("목록 조회는 음성을 합성하지 않습니다.");
            }
        };
        var commands =
                new CatalogCommandService(store, novels, ai, NovelExecutionSettings.baseline(), scheduler, mapper);
        var source = new CatalogModels.SourcePage(cards(1), Map.of(), 0);

        // 실행: 같은 원문의 영어/한국어를 별도로 완료하고 새 목록에서도 기존 영어를 재사용한다.
        String english = commands.start(
                1, "syosetu", new CatalogModels.Start(selector("RANKING", "en", null), "en-first", source), "trace-en");
        awaitReady(english);
        String korean = commands.start(
                1, "syosetu", new CatalogModels.Start(selector("RANKING", "ko", null), "ko-first", source), "trace-ko");
        awaitReady(korean);
        String reused = commands.start(1, "syosetu",
                new CatalogModels.Start(selector("SEARCH", "en", "猫"), "en-search", source), "trace-search");
        awaitReady(reused);

        // 두 언어를 모두 저장한 뒤 저장소 인스턴스만 새로 만들어 영어 표시의 지속성을 확인한다.
        var englishItem = new CatalogStore(jdbc, mapper, manager).snapshot(1, english).items().getFirst();

        // 검증: 영어를 한국어 필드로 노출하지 않고 중복 조회도 유료 실행을 추가하지 않는다.
        assertThat(englishItem.title().translatedText()).isEqualTo("English title");
        assertThat(englishItem.title().targetLanguage()).isEqualTo("en");
        assertThat(englishItem.title().ko()).isNull();
        assertThat(store.snapshot(1, korean).items().getFirst().title().ko()).isEqualTo("한국어 title");
        assertThat(calls.get()).isEqualTo(2);
        assertThatThrownBy(()
                                   -> commands.start(1, "syosetu",
                                           new CatalogModels.Start(selector("RANKING", "ko", null), "en-first", source),
                                           "conflict"))
                .hasMessage("IDEMPOTENCY_CONFLICT");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM novel_catalog_translation", Integer.class)).isEqualTo(2);
    }

    // 50개 작품의 도착 순서와 원본 순위를 저장소 재시작과 실패 항목 재시도 이후에도 유지한다.
    @Test
    void fiftyCardsPersistCompletionOrderAndOriginalRankAcrossRestart() {
        // 준비: 순위순 원문은 아직 화면에 도착하지 않았다.
        var cards = cards(50);
        String id = create("first", selector("RANKING", "ko", null), cards);
        assertThat(store.snapshot(1, id).items()).isEmpty();
        List<Integer> order = new ArrayList<>(List.of(1, 7, 15, 3));
        for (int rank = 1; rank <= 50; rank++)
            if (!order.contains(rank))
                order.add(rank);

        // 실행: 제어된 provider 완료 순서를 그대로 저장한다.
        for (int rank : order) {
            var owner = store.claim("key" + rank, 60000);
            if (rank == 20)
                store.failed(owner, "FIXTURE_FAILURE");
            else
                store.ready(owner, Map.of("title", "제목" + rank, "synopsis", "소개"), Map.of());
        }
        var restarted = new CatalogStore(jdbc, mapper, manager);
        var snapshot = restarted.snapshot(1, id);

        // 검증: 중간 실패가 뒤 카드를 막지 않고 cursor/실제 순위는 재조회에도 유지된다.
        assertThat(snapshot.items()).extracting(CatalogModels.Item::rank).containsExactlyElementsOf(order);
        assertThat(snapshot.ready()).isEqualTo(49);
        assertThat(snapshot.failed()).isEqualTo(1);
        assertThat(snapshot.state()).isEqualTo("PARTIAL");
        long arrival =
                snapshot.items().stream().filter(item -> item.rank() == 20).findFirst().orElseThrow().arrivalSequence();

        // 처음 실패한 카드의 도착 번호를 보관한 뒤 한 카드만 복구해 번호가 유지되는지 대조한다.
        restarted.retry(1, id, "n20a", "retry-one");
        restarted.ready(restarted.claim("key20", 60000), Map.of("title", "회복"), Map.of());
        assertThat(restarted.snapshot(1, id).state()).isEqualTo("SUCCEEDED");
        assertThat(restarted.snapshot(1, id).items())
                .extracting(CatalogModels.Item::rank)
                .containsExactlyElementsOf(order);
        assertThat(restarted.snapshot(1, id)
                           .items()
                           .stream()
                           .filter(item -> item.rank() == 20)
                           .findFirst()
                           .orElseThrow()
                           .arrivalSequence())
                .isEqualTo(arrival);
    }

    // 공유 결과를 두 목록이 구독할 수 있다. 만료된 선점은 늦은 결과를 반영하지 못하고 모든 조회가 취소되면 새 실행을 선점하지 않는다.
    @Test
    void sharedWorkHasIndependentConsumersAndStaleOwnerCannotPublishAfterExpiry() {
        // 준비: 두 목록이 같은 cache key를 구독한다.
        String first = create("first", selector("RANKING", "ko", null), cards(1));
        String second = create("second", selector("SEARCH", "ko", "猫"), cards(1));
        store.cancel(1, first);
        var owner = store.claim("key1", 60000);
        assertThat(owner).isNotNull();
        assertThat(new CatalogStore(jdbc, mapper, manager).claim("key1", 60000)).isNull();

        // 실행: 중단된 프로세스의 조회는 실패만 노출하고 유료 실행을 시작하지 않는다.
        jdbc.update("UPDATE novel_catalog_translation SET lease_until=0 WHERE cache_key='key1'");
        assertThat(store.snapshot(1, second).failed()).isEqualTo(1);
        assertThat(store.ready(owner, Map.of("title", "늦은 값"), Map.of())).isFalse();
        assertThatThrownBy(() -> store.snapshot(2, second)).hasMessage("CATALOG_NOT_FOUND");

        // 늦은 저장과 계정 범위 위반을 확인한 뒤 명시 재시도와 마지막 구독 취소를 순서대로 실행한다.
        store.retry(1, second, "n1a", "retry");
        store.cancel(1, second);

        // 검증: 마지막 소비자도 떠나면 queue에서 provider를 시작할 수 없다.
        assertThat(store.claim("key1", 60000)).isNull();
        assertThat(jdbc.queryForObject(
                           "SELECT attempt_count FROM novel_catalog_translation WHERE cache_key='key1'", Integer.class))
                .isEqualTo(1);
    }

    // 준비된 공개 번역은 새 목록에 먼저 도착한다. 같은 요청 키는 원래 선택 조건에만 다시 사용할 수 있다.
    @Test
    void cachedCardsArriveFirstAndRequestKeysCannotChangeSelector() {
        // 준비
        String first = create("first", selector("RANKING", "ko", null), cards(3));
        store.ready(store.claim("key3", 60000), Map.of("title", "캐시"), Map.of());

        // 실행 및 검증: 바뀐 검색어/순위는 준비된 번역을 먼저 노출한다.
        String second = create("second", selector("SEARCH", "ko", "猫"), cards(3));
        assertThat(store.snapshot(1, second).items()).extracting(CatalogModels.Item::rank).containsExactly(3);
        assertThat(store.snapshot(1, second).items().getFirst().cached()).isTrue();

        // 새 검색에서 캐시 순서를 확인한 뒤 같은 요청 키의 일치·충돌 결과를 대조한다.
        assertThat(create("first", selector("RANKING", "ko", null), cards(3))).isEqualTo(first);
        assertThatThrownBy(() -> create("first", selector("SEARCH", "ko", "猫"), cards(3)))
                .hasMessage("IDEMPOTENCY_CONFLICT");
    }

    // 프로세스 중단으로 오래 남은 대기 상태는 조회에서 실패 처리하며 사용자 재시도는 새 대기 시각을 기록한다.
    @Test
    void abandonedPendingQueueBecomesRetryableWithoutAutomaticGeneration() {
        // 준비: 프로세스가 실행 전에 중단된 영속 대기 항목.
        String id = create("queue", selector("RANKING", "ko", null), cards(1));
        jdbc.update("UPDATE novel_catalog_translation SET updated_at=0 WHERE cache_key='key1'");

        // 실행: 조회는 실패만 확정하고 명시 재시도는 새 대기 시간을 시작한다.
        assertThat(store.snapshot(1, id).items().getFirst().errorCode()).isEqualTo("CATALOG_QUEUE_INTERRUPTED");
        // 실패가 드러난 다음 명시 재시도만 허용되는지 확인하고 시도 횟수 증가 없이 대기 상태가 복원되는지 검증한다.
        store.retry(1, id, "n1a", "retry-pending");

        // 검증: 재시도 직후 과거 timestamp 때문에 다시 실패하거나 호출을 시작하지 않는다.
        assertThat(store.snapshot(1, id).items().getFirst().status()).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject(
                           "SELECT attempt_count FROM novel_catalog_translation WHERE cache_key='key1'", Integer.class))
                .isZero();
    }

    // 아직 대기 기한 이내인 작업은 조회할 수 있고 오래된 고아 대기만 실행 선점 없이 실패로 처리한다.
    @Test
    void twoMinuteQueueWaitIsPendingButFiveMinuteOrphanFailsWithoutClaiming() {
        // 준비: 정상 C4 목록의 대기 시간은 provider 실행 시간과 분리한다.
        String id = create("queue-budget", selector("RANKING", "ko", null), cards(1));
        jdbc.update("UPDATE novel_catalog_translation SET updated_at=? WHERE cache_key='key1'",
                System.currentTimeMillis() - 121000);

        // 실행 및 검증: 2분 대기는 유효하고 5분을 넘긴 고아 항목만 조회에서 실패로 확정한다.
        assertThat(store.snapshot(1, id).failed()).isZero();
        assertThat(store.pending(1, id)).containsExactly("key1");
        jdbc.update("UPDATE novel_catalog_translation SET updated_at=? WHERE cache_key='key1'",
                // 정상 대기 시간을 검증한 뒤 저장 시각을 고아 기준 밖으로 움직인다.
                System.currentTimeMillis() - 301000);
        assertThat(store.snapshot(1, id).items().getFirst().errorCode()).isEqualTo("CATALOG_QUEUE_INTERRUPTED");
        assertThat(jdbc.queryForObject(
                           "SELECT attempt_count FROM novel_catalog_translation WHERE cache_key='key1'", Integer.class))
                .isZero();
    }

    // 목록 업무는 실제 대기를 지나도 제공자 실행 및 저장 임대 예산을 각각 온전히 받는다.
    @Test
    void queuedCardReceivesFullProviderBudgetAndSeparateCommitLease() throws Exception {
        // 준비: 공유 슬롯을 점유하여 목록을 실제 scheduler 대기열에 둔다.
        scheduler.close();
        scheduler = new FairAiScheduler(1, 256);
        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        scheduler.submit("existing", 1, System.nanoTime() + TimeUnit.SECONDS.toNanos(10), ignored -> {}, () -> {
            // 실행 슬롯을 점유했다는 신호를 보낸 뒤 테스트가 대기를 끝낼 때까지 유지한다.
            blockerEntered.countDown();
            releaseBlocker.await(5, TimeUnit.SECONDS);
            return null;
        });
        assertThat(blockerEntered.await(2, TimeUnit.SECONDS)).isTrue();
        AtomicLong providerBudget = new AtomicLong();
        AtomicLong leaseRemaining = new AtomicLong();
        NovelPorts.Ai ai = new NovelPorts.Ai() {
            public String model() {
                return "test-openai";
            }
            public String speechModel() {
                return "test-speech";
            }
            public NovelPorts.Translation translate(
                    String trace, List<SourceEpisode.Segment> items, List<String> context, long remaining) {
                // 모델에 전달된 실행 기한과 실행 중 저장 행의 임대를 별도로 기록한다.
                providerBudget.set(remaining);
                leaseRemaining.set(
                        jdbc.queryForObject(
                                "SELECT lease_until FROM novel_catalog_translation WHERE state='RUNNING'", Long.class)
                        - System.currentTimeMillis());
                Map<String, String> result = new HashMap<>();
                items.forEach(item -> result.put(item.id(), "검증 번역"));
                return new NovelPorts.Translation(result, "OPENAI", model(), 10, 10);
            }
            public NovelPorts.Speech synthesize(String id, String text, String language, long remaining) {
                throw new AssertionError("목록은 음성을 합성하지 않는다");
            }
        };
        var commands =
                new CatalogCommandService(store, novels, ai, NovelExecutionSettings.baseline(), scheduler, mapper);
        String id = commands.start(1, "syosyetu",
                new CatalogModels.Start(selector("RANKING", "ko", null), "delayed",
                        new CatalogModels.SourcePage(cards(1), Map.of(), 0)),
                "trace-queue");

        // 실행: 실제 대기를 거친 뒤에도 provider 120초와 저장 여유가 그대로 주어진다.
        try {
            Thread.sleep(1200);
        } finally {
            releaseBlocker.countDown();
        }
        awaitReady(id);
        assertThat(providerBudget.get()).isEqualTo(120000);
        assertThat(leaseRemaining.get()).isBetween(149000L, 150000L);
        assertThat(jdbc.queryForObject("SELECT attempt_count FROM novel_catalog_translation", Integer.class))
                .isEqualTo(1);
    }

    // 검색어·순위·계정이 달라도 같은 공개 번역을 재사용하며 실제 원문이 달라진 경우에만 생성 작업을 새로 수행한다.
    @Test
    void commandReusesTranslationAcrossRankQueryAndActorButNotSourceChange() throws Exception {
        // 준비: 실제 service orchestration, 제어된 AI port.
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        NovelPorts.Ai ai = new NovelPorts.Ai() {
            public String model() {
                return "test-openai";
            }
            public String speechModel() {
                return "test-speech";
            }
            public NovelPorts.Translation translate(
                    String trace, List<SourceEpisode.Segment> items, List<String> context, long remaining) {
                calls.incrementAndGet();
                // 첫 모델 요청이 시작됐는지 알리고 두 스냅샷의 연결과 취소를 확인하기 전에는 결과를 보류한다.
                entered.countDown();
                try {
                    assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException failure) {
                    throw new RuntimeException(failure);
                }
                Map<String, String> result = new HashMap<>();
                items.forEach(item -> result.put(item.id(), "검증 번역"));
                return new NovelPorts.Translation(result, "OPENAI", model(), 10, 10);
            }
            public NovelPorts.Speech synthesize(String id, String text, String language, long remaining) {
                throw new AssertionError("목록은 음성을 합성하지 않는다");
            }
        };
        var commands =
                new CatalogCommandService(store, novels, ai, NovelExecutionSettings.baseline(), scheduler, mapper);
        var ranking = new CatalogModels.Start(
                selector("RANKING", "ko", null), "ranking", new CatalogModels.SourcePage(cards(1), Map.of(), 0));
        String first = commands.start(1, "syosetu", ranking, "trace-one");
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        String same = commands.start(1, "syosyetu", ranking, "trace-two");
        var changedRank = new CatalogModels.SourceCard("n1a", 7, 0, "題1", "著者", "物語1", "", "", false);
        String second = commands.start(1, "syosetu",
                new CatalogModels.Start(selector("SEARCH", "ko", "物語"), "search",
                        new CatalogModels.SourcePage(List.of(changedRank), Map.of(), 0)),
                "trace-three");
        commands.cancel(1, first);

        // 실행: 하나의 구독 취소가 다른 목록의 유료 응답을 버리지 않는다.
        release.countDown();
        awaitReady(second);
        assertThat(same).isEqualTo(first);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(store.snapshot(1, second).items().getFirst().rank()).isEqualTo(7);
        commands.start(1, "syosetu",
                new CatalogModels.Start(selector("SEARCH", "ko", "다른검색"), "other-search", ranking.source()),
                "trace");
        assertThat(calls.get()).isEqualTo(1);

        // 검증: 다른 사용자도 같은 공개 번역을 재사용하고 변경된 원문만 새로 번역한다.
        String third = commands.start(2, "syosetu", ranking, "trace");
        awaitReady(2, third);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(store.snapshot(2, third).items().getFirst().cached()).isTrue();

        // 다른 계정의 완료 재사용을 확인한 뒤 작품 ID는 유지하고 실제 원문만 바꿔 새 실행을 유도한다.
        var changed = new CatalogModels.SourceCard("n1a", 1, 0, "新しい題", "著者", "物語1", "", "", false);
        String fourth = commands.start(1, "syosetu",
                new CatalogModels.Start(
                        ranking.selector(), "changed", new CatalogModels.SourcePage(List.of(changed), Map.of(), 0)),
                "trace");
        awaitReady(fourth);
        assertThat(calls.get()).isEqualTo(2);
    }

    private void awaitReady(String id) throws Exception {
        awaitReady(1, id);
    }

    // 계정의 스냅샷 완료를 제한된 시간 동안 폴링하고 조회 가능한 카드 한 건이 준비됐는지 확인한다.
    private void awaitReady(long actor, String id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (store.snapshot(actor, id).ready() == 0 && System.nanoTime() < deadline)
            Thread.sleep(10);

        // 대기 시간 안에 저장 완료로 전이했는지 마지막 조회로 검증한다.
        assertThat(store.snapshot(actor, id).ready()).isEqualTo(1);
    }
    private String create(String request, CatalogModels.Selector selector, List<CatalogModels.SourceCard> cards) {
        return store.create(1, "syosyetu", request, SentenceSegmenter.hash(selector.toString()), selector,
                new CatalogModels.SourcePage(cards, Map.of(), 0),
                cards.stream()
                        .map(card
                                -> new CatalogStore.Prepared("key" + card.rank(), "revision", "policy", card, Map.of()))
                        .toList(),
                "trace");
    }
    private static CatalogModels.Selector selector(String kind, String language, String keyword) {
        return new CatalogModels.Selector(kind, "daily", "0", keyword, 1, language);
    }
    // 테스트용으로 고정된 순위·순서·작품 식별자의 원문 카드를 요청한 개수만큼 만든다.
    private static List<CatalogModels.SourceCard> cards(int count) {
        List<CatalogModels.SourceCard> cards = new ArrayList<>();
        for (int i = 1; i <= count; i++)
            cards.add(
                    new CatalogModels.SourceCard("n" + i + "a", i, i - 1, "題" + i, "著者", "物語" + i, "", "", false));
        return cards;
    }
}
