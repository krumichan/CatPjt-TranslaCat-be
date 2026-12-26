package jp.co.translacat.global.config;

import jp.co.translacat.TranslacatApplication;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.mock.env.MockEnvironment;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 서비스마다 공개 클라이언트·설정과 탈퇴 의무를 같은 모드로 결정하는지 확인한다. */
class OptionalServiceOwnershipTest {
    // 운영 기동과 같은 제외 필터로 실제 패키지를 검사한다.
    private ClassPathScanningCandidateComponentProvider components(MockEnvironment environment) {
        var filter = new OptionalServiceFilter();
        filter.setEnvironment(environment);
        var scanner = new ClassPathScanningCandidateComponentProvider(true, environment);
        scanner.addExcludeFilter(filter);
        return scanner;
    }

    // 자동 설정과 테스트 필터를 유지한 채 운영 진입점에 서비스 경계가 실제로 연결되어야 한다.
    @Test
    void applicationInstallsTheServiceFilter() {
        var scan = TranslacatApplication.class.getAnnotation(ComponentScan.class);
        var filters = Arrays.stream(scan.excludeFilters()).flatMap(item -> Arrays.stream(item.classes())).toList();

        assertThat(filters).contains(OptionalServiceFilter.class,
                org.springframework.boot.context.TypeExcludeFilter.class,
                org.springframework.boot.autoconfigure.AutoConfigurationExcludeFilter.class);
    }

    // 기능 정지와 정리 의무 종료는 서로 다른 단계다.
    @Test
    void onlyAbsentServicesLoseTheirNewDeletionObligation() {
        var environment = new MockEnvironment()
                .withProperty("translacat.services.chat", "CLEANUP_ONLY")
                .withProperty("translacat.services.ll", "ABSENT")
                .withProperty("listening.enabled", "true");

        var scanner = components(environment);
        var modes = CoreServiceModes.from(environment);

        assertThat(scanner.findCandidateComponents("jp.co.translacat.infrastructure.chat")).isEmpty();
        assertThat(scanner.findCandidateComponents("jp.co.translacat.domain.languagelearning")).isEmpty();
        assertThat(scanner.findCandidateComponents("jp.co.translacat.infrastructure.languagelearning")).isEmpty();
        assertThat(scanner.findCandidateComponents("jp.co.translacat.domain.listening")).isNotEmpty();
        assertThat(modes.absent("CHAT")).isFalse();
        assertThat(modes.absent("LL")).isTrue();
        assertThat(modes.absent("BE_DATA")).isFalse();
    }

    // 기존 배포의 기본 상태와 잘못된 모드가 조용히 기능을 제거하지 않는지 확인한다.
    @Test
    void defaultsRemainActiveAndTyposFail() {
        var environment = new MockEnvironment();
        var scanner = components(environment);

        assertThat(scanner.findCandidateComponents("jp.co.translacat.infrastructure.chat")).isNotEmpty();
        assertThat(scanner.findCandidateComponents("jp.co.translacat.domain.languagelearning")).isNotEmpty();
        assertThat(CoreServiceModes.from(environment).absent("LL")).isFalse();

        environment.setProperty("translacat.services.ll", "ABESNT");
        assertThatThrownBy(() -> CoreServiceModes.from(environment)).isInstanceOf(RuntimeException.class)
                .as("알 수 없는 모드는 기동을 거부한다");
    }

    // 다른 내장 서비스에 대한 설정을 건드리지 않고 공개 기능과 키·스케줄러를 함께 끈다.
    @Test
    void detachedCaptureOnlyKeepsDeletionWithoutAiOrCipher() {
        var settings = new MockEnvironment().withProperty("translacat.embedded.capture-enabled", "false")
                .withProperty("camera-translation.ocr-key", "unused");

        var scanner = components(settings);

        assertThat(scanner.findCandidateComponents("jp.co.translacat.domain.cameratranslation"))
                .extracting(bean -> bean.getBeanClassName())
                .containsExactlyInAnyOrder("jp.co.translacat.domain.cameratranslation.CameraOcrCleanup",
                        "jp.co.translacat.domain.cameratranslation.CameraOcrStore");
        assertThat(scanner.findCandidateComponents("jp.co.translacat.domain.wordbook"))
                .extracting(bean -> bean.getBeanClassName())
                .contains("jp.co.translacat.domain.wordbook.WordbookController");
    }

    // 정리 전용 상태, 명시적인 퇴역과 재활성화를 같은 설정으로 검증한다.
    @Test
    void retiringEmbeddedServicesRequiresBothSwitchesOff() {
        var settings = new MockEnvironment().withProperty("translacat.embedded.wordbook-enabled", "false")
                .withProperty("translacat.embedded.capture-cleanup-enabled", "false");
        String words = "jp.co.translacat.domain.wordbook";
        String camera = "jp.co.translacat.domain.cameratranslation";

        // 쓰기 진행 중에는 정리기를 강제로 끌 수 없다.
        var first = components(settings);
        assertThat(first.findCandidateComponents(words)).extracting(bean -> bean.getBeanClassName())
                .containsExactlyInAnyOrder(words + ".WordbookCleanup", words + ".WordbookStore");
        assertThat(first.findCandidateComponents(camera)).extracting(bean -> bean.getBeanClassName())
                .contains(camera + ".CameraOcrCleanup", camera + ".CameraOcrJobs");

        // 두 모듈을 모두 퇴역시켜도 다른 기능은 남는다.
        settings.setProperty("translacat.embedded.capture-enabled", "false");
        settings.setProperty("translacat.embedded.wordbook-cleanup-enabled", "false");
        var retired = components(settings);
        assertThat(retired.findCandidateComponents(camera)).isEmpty();
        assertThat(retired.findCandidateComponents(words)).isEmpty();
        assertThat(retired.findCandidateComponents("jp.co.translacat.infrastructure.chat")).isNotEmpty();

        // 내장 쓰기를 다시 켜면 같은 정리 책임과 API가 복구된다.
        settings.setProperty("translacat.embedded.wordbook-enabled", "true");
        assertThat(components(settings).findCandidateComponents(words)).extracting(bean -> bean.getBeanClassName())
                .contains(words + ".WordbookCleanup", words + ".WordbookController");
    }
}
