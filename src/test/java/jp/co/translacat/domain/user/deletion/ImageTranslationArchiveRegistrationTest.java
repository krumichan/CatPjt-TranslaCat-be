package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.user.profile.storage.port.ImageStoragePort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 구 이미지 표가 사라진 Core에서 기존 탈퇴 단계의 소유권과 기동 조건을 검사한다. */
class ImageTranslationArchiveRegistrationTest {
    private static final String ARCHIVE = "translacat.archive.image.enabled=";
    private static final String EXECUTION = "translacat.image-translation.enabled=true";
    private static final String ASSET = "translacat.image-translation.asset-secret=" + "a".repeat(32);
    private static final String STEP = "SRC:IMAGE_TRANSLATION";

    // 실제 컴포넌트 스캔 순서로 자격 조건을 평가하되 외부 실행기와 웹 서버는 로드하지 않는다.
    @ComponentScan(basePackages = "jp.co.translacat.domain.imagetranslation", useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = ".*\\.ImageTranslation(AccountLifecycle|Store|Assets|Links|Jobs|Input)"))
    @Import({AccountDeletionPersonalData.class, AccountDataLifecycleAccess.class})
    static class ImageSlice {}

    @TempDir
    Path root;

    // 원격 통신은 대역으로 제한하고, 로컬 SQL과 저장소 초기화에는 매번 빈 DB와 전용 경로를 쓴다.
    private ApplicationContextRunner context() {
        var dataSource = new SingleConnectionDataSource("jdbc:h2:mem:" + UUID.randomUUID(), true);
        var jdbc = new JdbcTemplate(dataSource);
        var profile = mock(ImageStoragePort.class);
        when(profile.supportsAccountDeletion()).thenReturn(true);

        // 이미지 표를 만들지 않아 로컬 준비 검사에 잘못 진입하면 실패한다.
        return new ApplicationContextRunner()
                .withUserConfiguration(ImageSlice.class)
                .withPropertyValues("translacat.image-translation.public-origin=https://example.invalid",
                        "translacat.image-translation.local-root=" + root)
                .withBean(SingleConnectionDataSource.class, () -> dataSource)
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(dataSource))
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(ImageStoragePort.class, () -> profile)
                .withBean("voice", AccountDeletionDomainCleanup.class, () -> owner("VOICE"))
                .withBean("novel", AccountDeletionDomainCleanup.class, () -> owner("NOVEL"));
    }

    // 원격 대역도 동일한 도메인 이름을 반환해야 기존 SRC 단계에 연결된다.
    private static AccountDeletionDomainCleanup owner(String name) {
        var cleanup = mock(AccountDeletionDomainCleanup.class);
        when(cleanup.domain()).thenReturn(name);
        return cleanup;
    }

    // 공통 탈퇴 준비 검사에 필요한 두 표만 비워 둔다.
    private static void prepareCore(JdbcTemplate jdbc) {
        jdbc.execute("create table account_deletion_object (id bigint)");
        jdbc.execute("create table profile_object_write (id bigint)");
    }

    // 미설정과 명시적 비활성 모두 기존 실행 설정과 로컬 표 검사를 그대로 유지한다.
    @ParameterizedTest
    @ValueSource(strings = {"", "false", "FALSE"})
    void localCleanupStillRequiresItsTables(String value) {
        var runner = context().withPropertyValues(ASSET, EXECUTION);
        if (!value.isEmpty()) {
            runner = runner.withPropertyValues(ARCHIVE + value);
        }

        runner.run(app -> {
            assertThat(app).hasNotFailed().hasBean("imageTranslationJobs");
            var data = app.getBean(AccountDeletionPersonalData.class);
            prepareCore(app.getBean(JdbcTemplate.class));

            assertThat(data.ownerSteps()).containsExactly(STEP, "SRC:NOVEL", "SRC:VOICE");
            assertThatThrownBy(data::requireReady).isInstanceOf(DataAccessException.class)
                    .hasMessageContaining("image_translation_owner");
        });
    }

    // 기존 설치에서 자격이 없으면 로컬 처리기를 새로 등록하지 않는다.
    @Test
    void missingBindingDoesNotCreateAnOwner() {
        context().run(app -> {
            assertThat(app).hasNotFailed();
            assertThat(app.getBean(AccountDeletionPersonalData.class).ownerSteps())
                    .containsExactly("SRC:NOVEL", "SRC:VOICE");
        });
    }

    // 기존 자격을 보존해도 원격 소유자만 준비·재시도하며 다른 도메인의 단계는 유지한다.
    @Test
    void remoteOwnerRetriesSameOperationWithoutLocalTables() {
        var remote = owner("IMAGE_TRANSLATION");
        var operation = mock(AccountDeletionStore.Operation.class);
        when(remote.clean(operation)).thenReturn(false, true);

        context().withPropertyValues(ASSET, ARCHIVE + "TRUE")
                .withBean("archive", AccountDeletionDomainCleanup.class, () -> remote)
                .run(app -> {
                    assertThat(app).hasNotFailed().hasBean("imageTranslationStore")
                            .hasBean("imageTranslationAssets").doesNotHaveBean("imageTranslationJobs");
                    var data = app.getBean(AccountDeletionPersonalData.class);
                    prepareCore(app.getBean(JdbcTemplate.class));

                    data.requireReady();
                    assertThat(data.ownerSteps()).containsExactly(STEP, "SRC:NOVEL", "SRC:VOICE");
                    assertThat(data.cleanOwner(STEP, operation)).isFalse();
                    assertThat(data.cleanOwner(STEP, operation)).isTrue();
                    verify(remote).requireReady();
                    verify(remote, times(2)).clean(operation);
                });
    }

    // 전환 순서가 잘못되어 같은 소유자가 두 번 등록되면 신규 접수를 막아야 한다.
    @Test
    void duplicateOwnersBlockAcceptance() {
        context().withPropertyValues(ASSET, ARCHIVE + "false")
                .withBean("archive", AccountDeletionDomainCleanup.class, () -> owner("IMAGE_TRANSLATION"))
                .run(app -> {
                    assertThat(app).hasNotFailed();
                    var data = app.getBean(AccountDeletionPersonalData.class);
                    assertThatThrownBy(data::requireReady).isInstanceOf(IllegalStateException.class)
                            .hasMessage("Account deletion cleanup modules are not ready");
                });
    }

    // 원격 처리기가 누락되더라도 이미 접수된 단계를 로컬 처리나 성공으로 우회하지 않는다.
    @Test
    void detachedOwnerLeavesAnExistingStepUnfinished() {
        context().withPropertyValues(ASSET, ARCHIVE + "true").run(app -> {
            assertThat(app).hasNotFailed().doesNotHaveBean("imageTranslationAccountLifecycle");
            var data = app.getBean(AccountDeletionPersonalData.class);
            assertThat(data.cleanOwner(STEP, mock(AccountDeletionStore.Operation.class))).isFalse();
        });
    }

    // 자격 유무와 관계없이 구 실행과 원격 삭제를 동시에 설정하면 기동을 거부한다.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void remoteRejectsExecutionBeforeAssetCheck(boolean binding) {
        var runner = context().withPropertyValues(ARCHIVE + "true", EXECUTION);
        if (binding) {
            runner = runner.withPropertyValues(ASSET);
        }

        runner.run(app -> {
            assertThat(app).hasFailed();
            assertThat(app.getStartupFailure())
                    .hasRootCauseMessage("Image archive conflicts with legacy image execution");
        });
    }

    // 오타가 배타적 등록 조건 사이로 빠져 두 처리기가 모두 사라지지 않도록 차단한다.
    @Test
    void malformedSwitchFailsClosed() {
        context().withPropertyValues(ASSET, ARCHIVE + "on").run(app -> {
            assertThat(app).hasFailed();
            assertThat(app.getStartupFailure())
                    .hasRootCauseMessage("translacat.archive.image.enabled must be true or false");
        });
    }
}
