package jp.co.translacat.domain.screentranslation;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.config.OptionalServiceFilter;
import jp.co.translacat.global.config.ScreenServerOwner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 운영 세대 교체와 하위 기능의 독립 기동을 외부 서비스 없이 검증한다. */
class ScreenOwnershipTest {
    @TempDir
    Path directory;

    // 카메라 패키지를 완전히 제거한 운영 필터로도 화면 패키지의 선택 기능은 남아야 한다.
    @Test
    void scanDoesNotDependOnCamera() {
        var env = new MockEnvironment().withProperty("translacat.embedded.capture-enabled", "false")
                .withProperty("translacat.embedded.capture-cleanup-enabled", "false");
        var filter = new OptionalServiceFilter();
        filter.setEnvironment(env);
        var scanner = new ClassPathScanningCandidateComponentProvider(true, env);
        scanner.addExcludeFilter(filter);
        String screen = "jp.co.translacat.domain.screentranslation";

        assertThat(scanner.findCandidateComponents(screen)).extracting(bean -> bean.getBeanClassName())
                .containsExactly(screen + ".ScreenErrors");
        env.setProperty("translacat.screen-ai.enabled", "true");

        assertThat(scanner.findCandidateComponents(screen)).extracting(bean -> bean.getBeanClassName())
                .contains(screen + ".ScreenTranslationController", screen + ".ScreenAiClient")
                .doesNotContain(screen + ".AdminScreenTranslationController");
    }

    // CPU 단독 컨텍스트에는 AI 키, 사용량 테이블과 스케줄러를 제공하지 않는다.
    @Test
    void cpuStartsWithoutAiOrUsageTable() {
        try (var context = new AnnotationConfigApplicationContext()) {
            var props = Map.<String, Object>of(
                    "translacat.screen-server.enabled", "true",
                    "translacat.screen-server.dedicated", "true",
                    "translacat.screen-server.lock-file", directory.resolve("models.lock").toString(),
                    "translacat.runtime.scheduling-enabled", "false",
                    "translacat.ai.enabled", "false");
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("screen", props));
            context.registerBean(UserRepository.class, () -> mock(UserRepository.class));
            context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
            context.register(ScreenServerOwner.class);

            context.scan("jp.co.translacat.domain.screentranslation");
            context.refresh();

            assertThat(context.getBean(AdminScreenTranslationController.class)).isNotNull();
            assertThat(context.getBeansOfType(ScreenTranslationUsage.class)).isEmpty();
            assertThat(context.getBeansOfType(ScreenAiClient.class)).isEmpty();
            assertThat(context.getBean(ScreenServerOwner.class).allowed()).isTrue();
        }
    }

    // 잠금을 잃거나 세대가 바뀌면 이전 표는 폐기되고 새 인스턴스만 모델을 선택할 수 있다.
    @Test
    void onlyOneGenerationMayLoad() {
        var first = mock(ScreenServerOwner.class);
        var next = mock(ScreenServerOwner.class);
        when(first.allowed()).thenReturn(true);
        when(next.allowed()).thenReturn(true);
        String file = directory.resolve("model.lock").toString();
        var engine = mock(ScreenCpuEngine.class);
        var secondEngine = mock(ScreenCpuEngine.class);
        var runtime = new ScreenModelRuntime(engine, new ScreenHostLease(first, file), 300);
        var candidate = new ScreenModelRuntime(secondEngine, new ScreenHostLease(next, file), 300);

        try {
            var previous = runtime.select(1L, "basic");
            assertThatThrownBy(() -> candidate.select(1L, "game")).isInstanceOf(ScreenProblem.class);
            org.mockito.Mockito.verify(secondEngine, org.mockito.Mockito.never()).start("game");

            when(first.allowed()).thenReturn(false);
            runtime.expire();
            candidate.select(1L, "game");

            verify(secondEngine).start("game");
            assertThatThrownBy(() -> runtime.translate(1L, previous.generation(), "ja", "朝"))
                    .hasMessage("MODEL_REPLACED");
        } finally {
            runtime.shutdown();
            candidate.shutdown();
        }
    }

    // 공용 예약과 전용 사용량 작업의 중복 실행을 거절한다.
    @Test
    void dedicatedCleanupIsExclusive() throws Exception {
        var env = new MockEnvironment().withProperty("translacat.screen-ai.dedicated", "true")
                .withProperty("translacat.screen-ai.lock-file", directory.resolve("usage.lock").toString());
        var usage = mock(ScreenTranslationUsage.class);
        assertThatThrownBy(() -> new ScreenUsageMaintenance(usage, env)).isInstanceOf(IllegalStateException.class);
        env.setProperty("translacat.runtime.scheduling-enabled", "false");
        var first = new ScreenUsageMaintenance(usage, env);
        var otherUsage = mock(ScreenTranslationUsage.class);
        var other = new ScreenUsageMaintenance(otherUsage, env);

        try {
            first.start();
            assertThatThrownBy(other::start).isInstanceOf(java.nio.channels.OverlappingFileLockException.class);
            first.scheduledCleanup();

            verify(usage).purgeWithdrawn();
            verify(usage).purge();
            verifyNoInteractions(otherUsage);
        } finally {
            first.close();
            other.close();
        }
    }
}
