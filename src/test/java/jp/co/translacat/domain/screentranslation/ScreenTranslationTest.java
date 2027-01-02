package jp.co.translacat.domain.screentranslation;

import jp.co.translacat.domain.screentranslation.ScreenAiDtos.SegmentResult;
import jp.co.translacat.domain.screentranslation.ScreenAiDtos.SegmentStatus;
import jp.co.translacat.domain.screentranslation.ScreenAiDtos.TranslationRequest;
import jp.co.translacat.domain.screentranslation.ScreenAiDtos.TranslationResult;
import jp.co.translacat.domain.user.deletion.AccountDataLifecycleAccess;
import jp.co.translacat.domain.user.deletion.AccountDeletionStore;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.security.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ScreenTranslationTest {
    private static final String ROOT = "/api/v1/screen-translation";
    private static final String PATH = ROOT + "/translations";
    private final UUID id = UUID.randomUUID();
    private JdbcTemplate jdbc;
    private AccountDataLifecycleAccess accounts;
    private DataSourceTransactionManager manager;
    private ScreenTranslationUsage usage;
    private ScreenAiClient ai;
    private MockMvc http;
    private final UserRepository users = mock(UserRepository.class);
    private final User member = mock(User.class);

    // 실제 DDL과 계정 행 잠금을 사용하되 AI와 인증 주체는 합성 데이터만 사용한다.
    @BeforeEach
    void prepare() throws Exception {
        var ds = new DriverManagerDataSource(
                "jdbc:h2:mem:screen_" + id + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("create table `user` (id bigint primary key, account_state varchar(32))");
        jdbc.update("insert into `user` values (1,'ACTIVE'), (2,'ACTIVE')");
        String ddl = Files.readString(Path.of("scripts/sql/20270102_screen_translation_usage.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin", "");
        jdbc.execute(ddl);

        // 카메라 OCR 테이블 없이도 별도 사용량이 동작해야 한다.
        manager = new DataSourceTransactionManager(ds);
        accounts = new AccountDataLifecycleAccess(jdbc);
        usage = new ScreenTranslationUsage(jdbc, accounts, manager, 8, 3, true, false);
        ai = mock(ScreenAiClient.class);
        http = MockMvcBuilders.standaloneSetup(new ScreenTranslationController(usage, ai, users, true))
                .setControllerAdvice(new ScreenErrors())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).build();
        User user = mock(User.class);
        when(user.getId()).thenReturn(1L);
        when(user.getAuthority()).thenReturn(Role.ADMIN);
        when(member.isActiveAccount()).thenReturn(true);
        when(member.getAuthority()).thenReturn(Role.ADMIN);
        when(users.findById(1L)).thenReturn(java.util.Optional.of(member));
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(new UserPrincipal(user), ""));
    }

    // 다음 테스트에 사용자가 남지 않게 한다.
    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    // 보조 평면 문자를 포함해 총 4글자를 예약한다.
    private String request() {
        return """
                {"requestId":"%s","sourceLanguage":"ja","targetLanguage":"ko",
                 "segments":[{"id":"a","text":"朝🍵"},{"id":"b","text":"明日"}]}
                """.formatted(id);
    }

    // 성공한 줄만 정산하고 동일 키 재요청은 두 번째 모델 호출 전에 거부한다.
    @Test
    void settlesOnceAndPreservesOnlyText() throws Exception {
        // 준비
        when(ai.translate(any(), any())).thenReturn(new TranslationResult(id,
                List.of(new SegmentResult("a", SegmentStatus.TRANSLATED, "아침", null))));
        var sent = ArgumentCaptor.forClass(TranslationRequest.class);

        // 실행
        http.perform(post(PATH).contentType("application/json").content(request()))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.body.segments[1].status").value("FAILED"))
                .andExpect(jsonPath("$.body.usage.used").value(2))
                .andExpect(jsonPath("$.body.usage.remaining").value(6));
        http.perform(post(PATH).contentType("application/json").content(request()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.body.errorCode").value("DUPLICATE_REQUEST"));

        // 검증
        verify(ai).translate(sent.capture(), eq(Duration.ofSeconds(10)));
        assertThat(sent.getValue().segments()).allMatch(segment -> segment.context() == null);
        assertThat(usage.current(2L).attempts()).isZero();
        http.perform(get(ROOT + "/usage")).andExpect(status().isOk())
                .andExpect(jsonPath("$.body.attempts").value(1))
                .andExpect(jsonPath("$.body.reserved").value(0));
    }

    // 타임아웃도 시도 횟수에는 포함하되 원문 글자 예산을 반환한다.
    @Test
    void timeoutReleasesReservation() throws Exception {
        // 준비
        when(ai.translate(any(), any())).thenThrow(
                new ScreenAiClient.UpstreamFailure(ScreenAiClient.FailureKind.TIMEOUT));

        // 실행
        http.perform(post(PATH).contentType("application/json").content(request()))
                .andExpect(status().isGatewayTimeout());
        var now = usage.current(1L);

        // 검증
        assertThat(now.remaining()).isEqualTo(8);
        assertThat(now.attempts()).isEqualTo(1);
        assertThatThrownBy(() -> usage.reserve(1, id, 4)).hasMessage("DUPLICATE_REQUEST");
    }

    // 동시에 서로 다른 키를 제출해도 두 번째 창에서 같은 예산을 쓰지 못한다.
    @Test
    void concurrentCallsShareAnOwnerLock() throws Exception {
        // 준비
        var gate = new CyclicBarrier(2);
        try (var workers = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Boolean> attempt = () -> {
                gate.await(5, TimeUnit.SECONDS);
                try {
                    usage.reserve(1, UUID.randomUUID(), 6);
                    return true;
                } catch (ScreenProblem problem) {
                    assertThat(problem.getMessage()).isEqualTo("RATE_LIMITED");
                    return false;
                }
            };

            // 실행
            var first = workers.submit(attempt);
            var second = workers.submit(attempt);

            // 검증
            assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(true, false);
            assertThat(usage.current(1).reserved()).isEqualTo(6);
        }
    }

    // 월 전환과 중단된 예약을 구분하고 기한이 지난 정산을 막는다.
    @Test
    void abandonedReservationsAndNewMonths() {
        // 준비
        usage.reserve(1, id, 6);
        jdbc.update("update screen_translation_usage set started_ms=?", System.currentTimeMillis() - 61_000);

        // 실행·검증
        assertThat(usage.current(1).remaining()).isEqualTo(8);
        assertThatThrownBy(() -> usage.finish(1, id, 6)).hasMessage("TEMPORARILY_UNAVAILABLE");
        jdbc.update("update screen_translation_usage set started_ms=1, charged_chars=6");
        assertThat(usage.current(1).attempts()).isZero();
        usage.purge();
        assertThat(jdbc.queryForObject("select count(*) from screen_translation_usage", Long.class)).isZero();
    }

    // 요청 횟수와 글자 한도, 계정 상태, 언어 계약을 각각 적용한다.
    @Test
    void limitsAreEnforcedBeforeUpstream() throws Exception {
        // 준비
        var disabled = new ScreenTranslationUsage(jdbc, accounts, manager, 0, 0, true, false);
        var one = new ScreenTranslationUsage(jdbc, accounts, manager, 8, 1, true, false);
        UUID previous = UUID.randomUUID();

        // 실행·검증
        assertThatThrownBy(() -> disabled.reserve(1, id, 1)).hasMessage("SCREEN_AI_DISABLED");
        http.perform(post(PATH).contentType("application/json").content(request().replace("ja", "en")))
                .andExpect(status().isBadRequest());
        one.reserve(1, previous, 7);
        one.finish(1, previous, 7);
        assertThatThrownBy(() -> one.reserve(1, id, 1)).hasMessage("MONTHLY_LIMIT");
        http.perform(post(PATH).contentType("application/json").content(request()))
                .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.body.errorCode").value("MONTHLY_LIMIT"));
        jdbc.update("update `user` set account_state='DELETION_PENDING' where id=1");
        http.perform(get(ROOT + "/usage")).andExpect(status().isForbidden());
        verifyNoInteractions(ai);
    }

    // 명시한 관리자는 월 한도를 넘겨도 사용량을 계속 기록하고 같은 요청의 재전송은 거부한다.
    @Test
    void unlimitedAdminStillAccountsAndThrottles() {
        var free = new ScreenTranslationUsage(jdbc, accounts, manager, 1, 1, true, true);
        free.reserve(1L, id, 4);
        free.finish(1L, id, 4);

        assertThatThrownBy(() -> free.reserve(1L, id, 4)).hasMessage("DUPLICATE_REQUEST");
        for (int count = 1; count < 30; count++) {
            UUID request = UUID.randomUUID();
            free.reserve(1L, request, 4);
            free.finish(1L, request, 4);
        }

        var current = free.current(1L);
        assertThat(current.enabled()).isTrue();
        assertThat(current.unlimited()).isTrue();
        assertThat(current.attempts()).isEqualTo(30L);
        assertThat(current.used()).isEqualTo(120L);
        assertThatThrownBy(() -> free.reserve(1L, UUID.randomUUID(), 1)).hasMessage("RATE_LIMITED");
    }

    // 한도를 해제한 채 회원에게 공개하는 설정은 유료 호출 전에 거부한다.
    @Test
    void rejectsPublicUnlimitedConfiguration() {
        assertThatThrownBy(() -> new ScreenTranslationUsage(jdbc, accounts, manager, 0, 0, false, true))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(ai);
    }

    // 이전에 발급된 관리자의 세션도 권한을 회수하면 무제한 사용량을 조회하거나 요청할 수 없다.
    @Test
    void unlimitedAdminRechecksPermission() throws Exception {
        var free = new ScreenTranslationUsage(jdbc, accounts, manager, 0, 0, true, true);
        var api = MockMvcBuilders.standaloneSetup(new ScreenTranslationController(free, ai, users, true))
                .setControllerAdvice(new ScreenErrors())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).build();

        api.perform(get(ROOT + "/usage")).andExpect(status().isOk())
                .andExpect(jsonPath("$.body.unlimited").value(true))
                .andExpect(jsonPath("$.body.enabled").value(true));
        when(member.getAuthority()).thenReturn(Role.USER);

        api.perform(get(ROOT + "/usage")).andExpect(status().isForbidden());
        api.perform(post(PATH).contentType("application/json").content(request())).andExpect(status().isForbidden());
        assertThat(free.current(1L).attempts()).isZero();
        verifyNoInteractions(ai);
    }

    // 관리자 등급이 회수된 뒤에는 조회·번역 모두 사용량을 예약하기 전에 막는다.
    @Test
    void roleRevocationStopsPilot() throws Exception {
        when(member.getAuthority()).thenReturn(Role.USER);

        http.perform(get(ROOT + "/usage")).andExpect(status().isForbidden());
        http.perform(post(PATH).contentType("application/json").content(request()))
                .andExpect(status().isForbidden());

        assertThat(usage.current(1L).attempts()).isZero();
        verifyNoInteractions(ai);
    }

    // 기존 Core에서 이미 접수하여 화면 전용 정리 단계가 없는 탈퇴도 대상 계정만 처리한다.
    @Test
    void dedicatedCleanupFindsEarlierWithdrawals() {
        usage.reserve(1L, id, 3);
        usage.reserve(2L, id, 4);
        jdbc.update("update `user` set account_state='DELETED' where id=2");

        usage.purgeWithdrawn();
        usage.purgeWithdrawn();

        assertThat(jdbc.queryForList("select owner_id from screen_translation_usage", Long.class)).containsExactly(1L);
    }

    // 이미 탈퇴가 시작된 계정에는 뒤늦게 도착한 결과를 기록하지 않는다.
    @Test
    void lateSettlementCannotResurrectDeletedUsage() {
        usage.reserve(1, id, 3);
        jdbc.update("update `user` set account_state='DELETION_PENDING' where id=1");
        var operation = mock(AccountDeletionStore.Operation.class);
        when(operation.userId()).thenReturn(1L);

        assertThat(new ScreenUsageCleanup(jdbc, accounts, manager).clean(operation)).isTrue();

        assertThatThrownBy(() -> usage.finish(1L, id, 3)).hasMessage("INACTIVE_ACCOUNT");
        assertThat(jdbc.queryForList("select owner_id from screen_translation_usage")).isEmpty();
    }

    // 화면 기능만 설치한 환경의 탈퇴 처리도 다른 계정의 기록을 유지한다.
    @Test
    void deletionRemovesOnlyTheRequestedOwner() {
        // 준비
        usage.reserve(1, id, 4);
        usage.reserve(2, id, 4);
        var operation = mock(AccountDeletionStore.Operation.class);
        when(operation.userId()).thenReturn(1L);
        var cleanup = new ScreenUsageCleanup(jdbc, accounts, manager);
        cleanup.requireReady();
        assertThat(cleanup.domain()).isEqualTo("SCREEN_TRANSLATION");
        assertThat(cleanup.clean(operation)).isFalse();
        jdbc.update("update `user` set account_state='DELETION_PENDING' where id=1");

        // 실행
        boolean done = cleanup.clean(operation);

        // 검증
        assertThat(done).isTrue();
        assertThat(jdbc.queryForList("select owner_id from screen_translation_usage", Long.class)).containsExactly(2L);
    }
}
