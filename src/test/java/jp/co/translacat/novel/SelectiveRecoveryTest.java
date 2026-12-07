package jp.co.translacat.novel;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.novel.application.*;
import jp.co.translacat.novel.domain.*;
import jp.co.translacat.novel.infrastructure.persistence.NovelStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class SelectiveRecoveryTest {
    NovelStore store;
    JdbcTemplate jdbc;
    SourceEpisode source;
    NovelRepository.Job owner;
    EpisodeKey key = new EpisodeKey("syosyetu", "n123aa", "1");
    // 테스트마다 H2 스키마와 회차를 준비하고 원본 실행의 소유권을 확보한다. 이후 시나리오는 이 lease에서 시작한다.
    @BeforeEach
    void setup() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("novel-embedded-h2.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        store = new NovelStore(jdbc, new DataSourceTransactionManager(ds), new ObjectMapper());

        // 스키마와 저장소를 만든 뒤 원문을 저장해 복구에서 참조할 개정과 문장 ID를 확정한다.
        source = new SentenceSegmenter().segment(key, "題", List.of("猫。犬。鳥。"), null, null);
        store.saveSource(key, source, System.currentTimeMillis());
        store.create(key, source, 1, "cache", "start");

        // 작업을 만든 다음 원본 실행을 선점해 이후 병합과 복구에 같은 소유권을 사용한다.
        owner = store.claim("cache", false, 60000).orElseThrow();
    }
    String id(int i) {
        return source.segments().get(i).id();
    }
    // 실패가 확인된 문장만 복구 소유권으로 넘기고 원본의 지연 응답이 그 문장을 덮을 수 없는지 검증한다.
    @Test
    void confirmedHoleRepairsDuringOriginalStreamAndLateOriginalCannotOverwrite() {
        store.merge(owner, Map.of(id(0), "고양이"), Map.of(id(1), "TRANSLATION_SCHEMA_INVALID"), 0, 0);

        // 오류가 저장된 다음에 해당 문장을 넘겨 중복 복구와 뒤늦은 원본 입력이 차단되는지 확인한다.
        var claim = store.claimRepair(owner, source, List.of(id(1)), "repair", "trace", 60000);
        assertThat(claim.claimed()).isTrue();
        assertThat(store.claimRepair(owner, source, List.of(id(1)), "other-tab", "trace", 60000).claimed()).isFalse();
        store.merge(owner, Map.of(id(1), "늦은 원래 값", id(2), "새"), Map.of(), 0, 0);
        assertThat(store.byCache("cache").orElseThrow().results()).doesNotContainKey(id(1));

        // 복구를 먼저 완료하고 원본을 나중에 닫아, 진행 상태와 최초 실패 이력이 독립인지 확인한다.
        assertThat(store.mergeRepair(claim.repair(), Map.of(id(1), "개"), Map.of(), 1, 1)).isTrue();
        store.finishRepair(claim.repair(), source);
        assertThat(store.byCache("cache").orElseThrow().state()).isEqualTo("RUNNING");
        store.finish(owner, source, false);
        assertThat(store.byCache("cache").orElseThrow().state()).isEqualTo("SUCCEEDED");
        assertThat(store.initialAttemptState(owner)).isEqualTo("PARTIAL");
        assertThat(jdbc.queryForObject(
                           "SELECT errors_json FROM novel_initial_attempt WHERE cache_key='cache'", String.class))
                .contains("TRANSLATION_SCHEMA_INVALID");
        assertThat(store.byCache("cache").orElseThrow().results())
                .containsEntry(id(0), "고양이")
                .containsEntry(id(1), "개");
    }
    // 미수신 문장은 복구 대상으로 거절되고 이미 승인된 문장은 새 작업 없이 처리되는지 검증한다.
    @Test
    void pendingIsNotRepairableAndReadyIsNoOp() {
        assertThatThrownBy(() -> store.claimRepair(owner, source, List.of(id(1)), "pending", "trace", 60000))
                .hasMessage("SEGMENT_STILL_PENDING");

        // 문장을 저장한 뒤 다시 요청해 아직 도착하지 않은 경우와 처리된 경우를 구분한다.
        store.merge(owner, Map.of(id(0), "고양이"), Map.of(), 0, 0);
        assertThat(store.claimRepair(owner, source, List.of(id(0)), "ready", "trace", 60000).claimed()).isFalse();
    }
    // 최초 실행이 PARTIAL로 끝나도 다른 저장소가 진행 중인 복구를 제치고 전체 실행을 시작하지 못하는지 검증한다.
    @Test
    void activeRepairOfTerminalPartialBlocksOriginalStartAndRetryFromAnotherInstance() {
        store.merge(owner, Map.of(id(0), "고양이", id(2), "새"), Map.of(id(1), "TAIL_INTERRUPTED"), 0, 0);
        store.finish(owner, source, false);
        var repair = store.claimRepair(owner, source, List.of(id(1)), "repair", "trace", 60000).repair();
        var second = new NovelStore(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), new ObjectMapper());

        // 초기 A lease는 끝났어도 복구 소유자가 살아 있는 동안 일반 start가 새 A를 만들지 못한다.
        assertThat(second.claim("cache", false, 60000)).isEmpty();
        assertThat(second.claim("cache", true, 60000)).isEmpty();

        // 일반 시작을 차단한 상태에서 복구만 호출 예산을 예약하고 누락 문장을 채우는지 검사한다.
        assertThat(store.reserveRepairCall(repair)).isTrue();
        assertThat(store.byCache("cache").orElseThrow().providerCalls()).isEqualTo(1);
        assertThat(store.mergeRepair(repair, Map.of(id(1), "개"), Map.of(), 1, 1)).isTrue();
        store.finishRepair(repair, source);
        assertThat(second.claim("cache", false, 60000)).isEmpty();
        assertThat(store.byCache("cache").orElseThrow().state()).isEqualTo("SUCCEEDED");
        assertThat(store.initialAttemptState(owner)).isEqualTo("PARTIAL");
    }
    // 정상 원본 실행의 다른 문장 병합은 허용하되, lease 만료 후에는 살아 있는 복구를 두고 전체 재선점이 불가능한지 검증한다.
    @Test
    void activeHoleRepairBlocksExpiredOriginalReclaimWithoutBlockingHealthyOriginal() {
        store.merge(owner, Map.of(id(0), "고양이"), Map.of(id(1), "HOLE"), 0, 0);
        var repair = store.claimRepair(owner, source, List.of(id(1)), "repair", "trace", 60000).repair();
        assertThat(store.merge(owner, Map.of(id(2), "새"), Map.of(), 0, 0)).isTrue();

        // 건강한 원본 쓰기를 확인한 뒤 원본 lease만 만료시켜 복구가 재선점을 막는 조건을 만든다.
        jdbc.update("UPDATE novel_translation_job SET lease_until=0 WHERE cache_key='cache'");
        assertThat(store.claim("cache", false, 60000)).isEmpty();
        assertThat(store.reserveRepairCall(repair)).isTrue();
        assertThat(store.byCache("cache").orElseThrow().results())
                .containsEntry(id(0), "고양이")
                .containsEntry(id(2), "새");
    }
    // 복구가 없는 원본 실행의 lease는 만료 후 재선점할 수 있고 이전 토큰은 호출을 예약하지 못하는지 검증한다.
    @Test
    void expiredOriginalWithoutRepairRetainsExistingReclaimBehavior() {
        jdbc.update("UPDATE novel_translation_job SET lease_until=0 WHERE cache_key='cache'");
        assertThat(store.claim("cache", false, 60000)).isPresent();
        assertThat(store.reserveCall(owner)).isFalse();
    }
    // 복구에 넘긴 작업을 취소하면 원본 재시도는 차단하고, 명시 복구는 누락 문장만 다시 획득하는지 검증한다.
    @Test
    void cancelledHandoffCannotRestartOriginalButExplicitRepairResumesOnlyMissingTargets() {
        store.merge(owner, Map.of(id(0), "고양이", id(2), "새"), Map.of(id(1), "TAIL"), 0, 0);
        store.finish(owner, source, false);
        var oldRepair = store.claimRepair(owner, source, List.of(id(1)), "first-repair", "trace", 60000).repair();
        store.cancel(key, owner.id(), 1, source);

        // 인계한 target는 원래 A의 신규 실행이 아니라 명시적 복구로만 다시 소유할 수 있다.
        assertThat(store.claim("cache", true, 60000)).isEmpty();
        var resumed = store.claimRepair(owner, source, List.of(id(0), id(1), id(2)), "resume-repair", "trace", 60000)
                              .repair();
        assertThat(resumed.targetIds()).containsExactly(id(1));

        // 재개 시도의 쓰기를 허용하기 전에 취소된 복구 토큰이 무효인지 확인한다.
        assertThat(store.mergeRepair(oldRepair, Map.of(id(1), "과거"), Map.of(), 0, 0)).isFalse();
        assertThat(store.mergeRepair(resumed, Map.of(id(1), "개"), Map.of(), 0, 0)).isTrue();
        store.finishRepair(resumed, source);
        assertThat(store.byCache("cache").orElseThrow().state()).isEqualTo("SUCCEEDED");
        assertThat(store.byCache("cache").orElseThrow().results())
                .containsEntry(id(0), "고양이")
                .containsEntry(id(1), "개")
                .containsEntry(id(2), "새");
        assertThat(store.initialAttemptState(owner)).isEqualTo("PARTIAL");
    }
    // 복구에 인계하지 않은 원본 작업은 취소 후 명시 재시도할 수 있고, 과거 소유권은 더 이상 과금할 수 없는지 검증한다.
    @Test
    void cancelledOriginalWithoutHandoffStillAllowsExplicitOriginalRetry() {
        store.cancel(key, owner.id(), 1, source);
        assertThat(store.claim("cache", true, 60000)).isPresent();
        assertThat(store.reserveCall(owner)).isFalse();
    }
    // 복구를 선점한 뒤 원래 작업을 취소하면 지연 복구 쓰기가 거절되고 기존 승인값은 남는지 검증한다.
    @Test
    void cancellationAndSourceChangeFenceRepairAndPreserveGoodValues() {
        store.merge(owner, Map.of(id(0), "고양이"), Map.of(id(1), "TAIL_INTERRUPTED"), 0, 0);
        var repair = store.claimRepair(owner, source, List.of(id(1)), "repair", "trace", 60000).repair();

        // 활성 복구를 먼저 만든 뒤 취소해 늦은 provider 쓰기를 재현한다.
        store.cancel(key, owner.id(), 1, source);
        assertThat(store.mergeRepair(repair, Map.of(id(1), "개"), Map.of(), 1, 1)).isFalse();
        assertThat(store.byCache("cache").orElseThrow().results()).containsOnlyKeys(id(0));
    }
    // 원본 실행이 계속 진행 중이어도 같은 문장에 대한 뒤이은 값이 승인된 첫 결과를 덮지 못하는지 검증한다.
    @Test
    void acceptedOriginalValuesAreImmutableEvenBeforeProviderCompletion() {
        store.merge(owner, Map.of(id(0), "고양이"), Map.of(), 0, 0);
        store.merge(owner, Map.of(id(0), "변경"), Map.of(), 0, 0);
        assertThat(store.byCache("cache").orElseThrow().results()).containsEntry(id(0), "고양이");
    }
    // 부분 복구의 lease를 만료시키면 이전 결과는 거절되고 새 복구는 여전히 빠진 문장만 맡는지 검증한다.
    @Test
    void restartExpiredRepairCannotAcceptLateResultAndNewAttemptOnlyRequestsStillMissing() {
        store.merge(owner, Map.of(id(0), "고양이"), Map.of(id(1), "TAIL", id(2), "TAIL"), 0, 0);
        store.finish(owner, source, false);
        var repair = store.claimRepair(owner, source, List.of(id(1), id(2)), "first", "trace", 60000).repair();
        store.mergeRepair(repair, Map.of(id(1), "개"), Map.of(), 1, 1);

        // 승인된 문장을 먼저 저장한 뒤 만료와 정리를 실행해 재시도 대상이 정확히 남게 한다.
        jdbc.update("UPDATE novel_repair SET lease_until=0 WHERE repair_id=?", repair.id());
        store.expireAbandoned(store.byCache("cache").orElseThrow(), source);
        assertThat(store.mergeRepair(repair, Map.of(id(2), "과거"), Map.of(), 1, 1)).isFalse();

        // 늦은 쓰기가 거절된 것을 확인한 뒤 새 소유권으로 남은 문장만 완료한다.
        var resumed = store.claimRepair(owner, source, List.of(id(1), id(2)), "second", "trace", 60000).repair();
        assertThat(resumed.targetIds()).containsExactly(id(2));
        store.mergeRepair(resumed, Map.of(id(2), "새"), Map.of(), 1, 1);
        store.finishRepair(resumed, source);
        assertThat(store.byCache("cache").orElseThrow().state()).isEqualTo("SUCCEEDED");
        assertThat(store.initialAttemptState(owner)).isEqualTo("PARTIAL");
    }
    // 존재하지 않는 문장 ID는 인계 전에 거절하고 원문 개정이 바뀌면 이미 발급한 복구 토큰도 예약·쓰기에 쓸 수 없는지 검증한다.
    @Test
    void differentSourceCannotAcceptRepairAndUnknownIdsAreRejected() {
        store.merge(owner, Map.of(), Map.of(id(1), "TAIL"), 0, 0);
        assertThatThrownBy(() -> store.claimRepair(owner, source, List.of("wrong-id"), "bad", "trace", 60000))
                .hasMessage("SEGMENT_NOT_FOUND");
        var repair = store.claimRepair(owner, source, List.of(id(1)), "first", "trace", 60000).repair();

        // 기존 개정에서 복구 토큰을 얻은 뒤 원문을 교체해 지연된 예약과 쓰기를 시험한다.
        var changed = new SentenceSegmenter().segment(key, "題", List.of("別の本文。"), null, null);
        store.saveSource(key, changed, System.currentTimeMillis() + 1000);
        assertThat(store.reserveRepairCall(repair)).isFalse();
        assertThat(store.mergeRepair(repair, Map.of(id(1), "개"), Map.of(), 1, 1)).isFalse();
    }

    // 검증된 문장이 DB 장애로 커밋되지 않아도 쓰기 복구만 재실행하며 유료 모델 재호출이나 타 계정 복구를 허용하지 않는지 검증한다.
    @Test
    void validatedResultWhoseDbCommitFailedIsPersistedWithoutAnotherModelCall() throws Exception {
        // 첫 문장의 DB 쓰기만 실패하게 해 provider 응답 실패와 저장 실패를 구별한다.
        var broken = org.mockito.Mockito.spy(store);
        var failWrites = new java.util.concurrent.atomic.AtomicBoolean(true);
        org.mockito.Mockito
                .doAnswer(invocation -> {
                    Map<String, String> values = invocation.getArgument(1);
                    if (failWrites.get() && values.containsKey(id(0)))
                        throw new org.springframework.dao.DataAccessResourceFailureException(
                                "synthetic storage outage");
                    return invocation.callRealMethod();
                })
                .when(broken)
                .merge(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyMap(),
                        org.mockito.ArgumentMatchers.anyMap(), org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.anyLong());

        // 점진 provider가 번역값을 전달하되 완료 확인은 실패하는 상황을 구성한다.
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        NovelPorts.Ai ai = new NovelPorts.Ai() {
            public String model() {
                return "test";
            }
            public String speechModel() {
                return "speech";
            }
            public boolean progressiveAEnabled() {
                return true;
            }
            public NovelPorts.Translation translate(
                    String trace, List<SourceEpisode.Segment> items, List<String> context, long left) {
                calls.incrementAndGet();
                throw new AssertionError("No regeneration of retained result");
            }
            public NovelPorts.Speech synthesize(String trace, String text, String language, long left) {
                throw new AssertionError();
            }
            /** 유료 호출 하나에서 문장을 차례로 넘긴 다음 최종 스트림 확인 실패를 발생시킨다. */
            public NovelPorts.Translation translateProgressive(String trace, String callId,
                    List<SourceEpisode.Segment> items, List<String> context, Map<String, String> glossary, long left,
                    TranslationOptions.ResponseShape shape, TranslationOptions.ValidationPolicy validation,
                    TranslationOptions.AnnotationPolicy annotation,
                    java.util.function.BiConsumer<SourceEpisode.Segment, String> onValue,
                    java.util.function.BiConsumer<SourceEpisode.Segment, String> onError) {
                calls.incrementAndGet();
                for (var item : items)
                    onValue.accept(item, "정상 번역 " + item.order());

                // 전달된 문장과 끝까지 검증된 실행을 구분할 수 있게 마지막 단계에서 실패한다.
                throw new NovelProblem("PROGRESSIVE_PROVIDER_INCOMPLETE", 502);
            }
        };

        // 실제 명령·조회 서비스에 두 대역을 연결해야 저장 오류와 결과 보존 경로를 함께 검증할 수 있다.
        var query = new NovelQueryService(broken, ignored -> { throw new AssertionError(); }, ai, 600);
        var commands = new NovelCommandService(broken, query, ai, 5000);
        try {
            var started = commands.start(key, 2, source.revision(), "storage-failure", false);
            ReaderSnapshot partial = await(query, 2, started.jobId());
            assertThat(partial.segments().getFirst().errorCode()).isEqualTo("DB_PERSISTENCE_FAILED");
            assertThat(partial.completedSegments()).isEqualTo(2);

            // 부분 상태를 확인한 다음 DB를 복구하고 같은 문장에만 저장 재시도를 요청한다.
            failWrites.set(false);
            commands.repair(key, 2, started.jobId(), source.revision(), "storage-only-repair", id(0));
            var repaired = await(query, 2, started.jobId());
            assertThat(repaired.durableComplete()).isTrue();
            assertThat(repaired.initialAttemptState()).isEqualTo("PARTIAL");
            assertThat(calls.get()).isEqualTo(1);
            assertThat(repaired.segments().getFirst().ko()).isEqualTo("정상 번역 0");

            // 저장 후에도 작업 소유권을 지키고 이미 완료된 문장 요청에는 호출이 추가되지 않는지 확인한다.
            assertThatThrownBy(() -> commands.repair(key, 3, started.jobId(), source.revision(), "foreign", id(0)))
                    .hasMessage("JOB_NOT_FOUND");
            commands.repair(key, 2, started.jobId(), source.revision(), "already-ready", id(0));
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            commands.close();
        }
    }

    // 지정한 계정의 작업에서 QUEUED/RUNNING이 아닌 첫 상태를 반환한다. 5초 안에 끝나지 않으면 단언 오류를 낸다.
    private ReaderSnapshot await(NovelQueryService query, long actor, String jobId) throws Exception {
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end) {
            var snapshot = query.status(key, actor, jobId);
            if (!List.of("RUNNING", "QUEUED").contains(snapshot.state()))
                return snapshot;
            Thread.sleep(10);
        }
        throw new AssertionError("Recovery did not reach bounded terminal state");
    }
}
