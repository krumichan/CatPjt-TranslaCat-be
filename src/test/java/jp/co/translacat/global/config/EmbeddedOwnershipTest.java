package jp.co.translacat.global.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.context.expression.StandardBeanExpressionResolver;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.core.type.filter.RegexPatternTypeFilter;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** 실제 Spring 등록 조건으로 API·예약 작업·기존 탈퇴 처리기의 독립성을 확인한다. */
class EmbeddedOwnershipTest {
    // 데이터베이스나 AI 클라이언트를 만들지 않고 컴포넌트 등록 조건만 평가한다.
    private Set<String> components(MockEnvironment settings, String domain) {
        var factory = new DefaultListableBeanFactory();
        factory.setBeanExpressionResolver(new StandardBeanExpressionResolver());
        var scanner = new ClassPathBeanDefinitionScanner(factory, false, settings);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        scanner.addIncludeFilter(new RegexPatternTypeFilter(Pattern.compile(
                ".*\\.(AccountBookFixedCostBatch|SpendingAnalysisJobWorker|WordbookReplayWorker|CameraOcrWorker|WordbookCleanup"
                        + "|CameraOcrCleanup|NovelAccountDeletionCleanup|ListeningLifecycle)")));

        String root = domain.startsWith("batch.") ? "jp.co.translacat." : "jp.co.translacat.domain.";
        return scanner.findCandidateComponents(root + domain).stream()
                .map(bean -> bean.getBeanClassName())
                .map(name -> name.substring(name.lastIndexOf('.') + 1))
                .collect(Collectors.toSet());
    }

    // 기존 데이터 정리 시 JDBC 정리기만 남기고 다른 도메인 엔티티와 계정 위임은 건드리지 않는다.
    @Test
    void externalBookPersistenceExcludesOnlyTheEmbeddedModule() {
        // 준비
        var filter = new ExternalAccountbookPersistence().coreManagedClasses();
        var settings = new MockEnvironment().withProperty("translacat.embedded.accountbook-enabled", "false");
        var factory = new DefaultListableBeanFactory();
        factory.setBeanExpressionResolver(new StandardBeanExpressionResolver());
        var scanner = new ClassPathBeanDefinitionScanner(factory, true, settings);
        var exclusions = new OptionalServiceFilter();
        exclusions.setEnvironment(settings);
        scanner.addExcludeFilter(exclusions);

        // 실행
        var components = scanner.findCandidateComponents("jp.co.translacat.domain.accountbook").stream()
                .map(bean -> bean.getBeanClassName()).toList();

        // 검증
        assertThat(components).containsExactly("jp.co.translacat.domain.accountbook.lifecycle.LegacyAccountBookCleanup");
        assertThat(filter.matches("jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook")).isFalse();
        assertThat(filter.matches("jp.co.translacat.domain.currency.entity.Currency")).isFalse();
        assertThat(filter.matches("jp.co.translacat.domain.user.entity.User")).isTrue();
        assertThat(filter.matches("jp.co.translacat.infrastructure.featureauth.AccountbookNotificationDelivery")).isTrue();
    }

    // 설정이 없는 기존 배포와 가계부만 떼어 낸 배포를 비교한다.
    @Test
    void accountbookAndCurrencyStopTogetherWithoutStoppingOtherServices() {
        var defaults = new MockEnvironment();
        var external = new MockEnvironment().withProperty("translacat.embedded.accountbook-enabled", "false");

        assertThat(components(defaults, "accountbook"))
                .contains("AccountBookTransactionController", "SpendingAnalysisJobWorker");
        assertThat(components(defaults, "currency")).contains("CurrencyController");
        assertThat(components(defaults, "batch.accountbook")).contains("AccountBookFixedCostBatch");
        assertThat(components(external, "batch.accountbook")).isEmpty();
        assertThat(components(external, "accountbook")).isEmpty();
        assertThat(components(external, "currency")).isEmpty();
        assertThat(components(external, "wordbook")).contains("WordbookController", "WordbookReplayWorker");
        assertThat(components(external, "cameratranslation")).contains("CameraTranslationController", "CameraOcrWorker");
    }

    // 원격으로 전환해도 이미 맡은 탈퇴 작업은 계속 처리해야 한다.
    @Test
    void switchingWritersKeepsLocalCleanup() {
        var external = new MockEnvironment()
                .withProperty("translacat.embedded.capture-enabled", "false")
                .withProperty("translacat.embedded.wordbook-enabled", "false")
                .withProperty("listening.enabled", "false")
                .withProperty("listening.cleanup-enabled", "true");

        assertThat(components(external, "wordbook")).containsExactly("WordbookCleanup");
        assertThat(components(external, "cameratranslation")).containsExactly("CameraOcrCleanup");
        assertThat(components(external, "listening")).containsExactly("ListeningLifecycle");
    }

    // 로컬 쓰기가 가능하거나 이관 중이면 기존 정리기를 반드시 남긴다.
    @Test
    void onlyExplicitRetirementWithNativeRoutingRemovesNovelCleanup() {
        var settings = new MockEnvironment().withProperty("novel.gateway.legacy-cleanup-enabled", "false");
        assertThat(components(settings, "user.deletion")).contains("NovelAccountDeletionCleanup");

        settings.setProperty("novel.gateway.native-enabled", "true");
        assertThat(components(settings, "user.deletion")).doesNotContain("NovelAccountDeletionCleanup");

        settings.setProperty("novel.gateway.legacy-cleanup-enabled", "true");
        assertThat(components(settings, "user.deletion")).contains("NovelAccountDeletionCleanup");
    }
}
