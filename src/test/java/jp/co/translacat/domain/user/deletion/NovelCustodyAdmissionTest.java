package jp.co.translacat.domain.user.deletion;

import jp.co.translacat.domain.user.auth.AuthException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Core의 전환 경계가 수신기나 승인자를 호출하기 전에 신규 및 기존 작업을 보류하는지 확인한다. */
class NovelCustodyAdmissionTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final VerifiedNovelScopeSource source = mock(VerifiedNovelScopeSource.class);
    private final NovelCoreConsume.Wake wake = mock(NovelCoreConsume.Wake.class);
    private final DeletionFinalizationParticipant novel = participant(RegisteredNovelFinalizer.MODULE);
    private final DeletionFinalizationParticipant catalog = participant("novel-catalog-v1");

    /** 명시한 전환판에서 부모 검사기가 누락되면 준비 응답은 503이고 원래 새 작업을 집행하지 않는다. */
    @Test
    void refusesMissingPlacementWithoutConsultingRemoteApproval() {
        var core = coordinator(true, true, new StaticListableBeanFactory());
        var plan = roster();

        expectUnavailable(core);

        assertThat(core.available("fixture-operation", plan)).isFalse();
        verify(source, never()).readyForAdmission();
    }

    /** 접수 뒤 부모 배치가 바뀌면 같은 원장이 대기하며, 배치 복구 뒤에는 그 등록만 재개할 수 있다. */
    @Test
    void rechecksParentForAnExistingPlan() {
        var placement = mock(NovelHistoryPlacement.class);
        var core = coordinator(true, true, new StaticListableBeanFactory(Map.of("placement", placement)));
        var plan = roster();
        when(source.hasChannel()).thenReturn(true);
        when(source.readyForAdmission()).thenReturn(true);
        when(placement.allowsRemoteHistory()).thenReturn(true, false, true);

        assertThatCode(core::requireAdmissionReady).doesNotThrowAnyException();
        assertThat(core.available("fixture-operation", plan)).isFalse();
        assertThat(core.available("fixture-operation", plan)).isTrue();

        // 원장의 가용 조건 검사는 신규 접수 승인이나 외부 효과를 재호출하지 않는다.
        verify(source).readyForAdmission();
        verify(wake, never()).begin(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    /** 원격 선택과 구 직접 정리를 동시에 켜는 구성은 시작 시점에 거절한다. */
    @Test
    void refusesRetainedAndRemoteAtTheSameTime() {
        assertThatThrownBy(() -> coordinator(true, false, new StaticListableBeanFactory()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("NOVEL_SUCCESSOR_CONFIGURATION");
    }

    // 공개 02의 동일 초기화 경계를 쓰고 실제 전송 대신 준비 함수 호출 여부만 검증한다.
    private RegisteredDeletionFinalization coordinator(boolean custody, boolean detached,
            StaticListableBeanFactory placement) {
        var environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().addFirst(new MapPropertySource("custody-test", Map.of(
                "novel.release.successor-custody", custody, "novel.gateway.legacy-cleanup-enabled", !detached)));
        environment.setActiveProfiles("catalog-split");

        var coordinator = new RegisteredDeletionFinalization(jdbc, mock(AccountDeletionStore.class), null, null,
                mock(PlatformTransactionManager.class), List.of(novel, catalog), true);
        org.springframework.test.util.ReflectionTestUtils.setField(coordinator, "novelExternal", true);
        coordinator.configureDetachedHistory(environment,
                new StaticListableBeanFactory(Map.of("scope", source)).getBeanProvider(VerifiedNovelScopeSource.class));
        coordinator.installNovelCustodyPlacement(placement.getBeanProvider(NovelHistoryPlacement.class));
        coordinator.installNovelWake(wake);
        return coordinator;
    }

    // 양쪽 등록을 남겨 배치 실패를 등록 부재와 구분한다.
    private RegisteredDeletionFinalization.Plan roster() {
        var novelRegistration = new DeletionFinalizationParticipant.Registration(
                RegisteredNovelFinalizer.MODULE, "fixture", NovelSettlement.STEPS);
        var catalogRegistration = new DeletionFinalizationParticipant.Registration(
                "novel-catalog-v1", "fixture", List.of("CATALOG_AUDIT"));
        when(novel.matches("fixture-operation", novelRegistration)).thenReturn(true);
        when(catalog.matches("fixture-operation", catalogRegistration)).thenReturn(true);
        return new RegisteredDeletionFinalization.Plan(List.of(novelRegistration, catalogRegistration),
                List.of("BE_DATA", "BE_OBJECTS", "CORE_FINALIZE", "CATALOG_AUDIT", "SRC:NOVEL",
                        "NOVEL_REMOTE", "NOVEL_JOINT"));
    }

    // 다른 등록 모듈의 DB 권한을 시험 더블에 넘기지 않는다.
    private static DeletionFinalizationParticipant participant(String module) {
        var participant = mock(DeletionFinalizationParticipant.class);
        when(participant.id()).thenReturn(module);
        return participant;
    }

    // 기존 공개 준비 실패 코드만 검사한다.
    private static void expectUnavailable(RegisteredDeletionFinalization core) {
        assertThatThrownBy(core::requireAdmissionReady).isInstanceOfSatisfying(AuthException.class,
                exception -> assertThat(exception.getStatus().value()).isEqualTo(503));
    }
}
