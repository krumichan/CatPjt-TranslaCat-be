package jp.co.translacat.infrastructure.novel.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.novel.platform.service.PlatformService;
import jp.co.translacat.infrastructure.scraping.kakuyomu.parser.KakuyomuParser;
import jp.co.translacat.infrastructure.scraping.syosetu.parser.SyosetuParser;
import jp.co.translacat.novel.application.NovelExecutionSettings;
import jp.co.translacat.novel.application.NovelPorts;
import jp.co.translacat.novel.infrastructure.japanese.NovelRubyFormatter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class NovelCatalogSourceModeTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(NovelCatalogSourceAdapter.class, NovelProviderController.class)
            .withBean(ObjectMapper.class, () -> new ObjectMapper())
            .withBean(PlatformService.class, () -> mock(PlatformService.class))
            .withBean(SyosetuParser.class, () -> new SyosetuParser())
            .withBean(KakuyomuParser.class, () -> new KakuyomuParser());

    // 외부 공급자를 끈 상태에서는 기존 내장 모드만 원문 수집기를 보유한다.
    @Test
    void onlyEmbeddedCatalogNeedsSourceWithoutProviders() {
        context.run(beans -> assertThat(beans).hasSingleBean(NovelCatalogSourceAdapter.class)
                .doesNotHaveBean(NovelProviderController.class));

        context.withPropertyValues("novel.gateway.native-enabled=true")
                .run(beans -> assertThat(beans).doesNotHaveBean(NovelCatalogSourceAdapter.class)
                        .doesNotHaveBean(NovelProviderController.class));
    }

    // 원격 저장을 켜도 Core에 명시적으로 남긴 내부 원문 공급 계약은 유지한다.
    @Test
    void providerStartsWithOneSourceInEitherGatewayMode() {
        var provider = context
                .withBean(NovelPorts.Source.class, () -> mock(NovelPorts.Source.class))
                .withBean(NovelPorts.Ai.class, () -> mock(NovelPorts.Ai.class))
                .withBean(NovelExecutionSettings.class, () -> mock(NovelExecutionSettings.class))
                .withBean(NovelRubyFormatter.class, () -> mock(NovelRubyFormatter.class))
                .withPropertyValues("novel.gateway.providers.enabled=true",
                        "novel.gateway.providers.source-key=" + "s".repeat(32),
                        "novel.gateway.providers.translation-key=" + "t".repeat(32),
                        "novel.gateway.providers.wav-key=" + "w".repeat(32));

        // 각 모드의 실제 컨트롤러 생성까지 확인해 누락과 중복 등록을 함께 잡는다.
        for (boolean remote : new boolean[]{false, true}) {
            provider.withPropertyValues("novel.gateway.native-enabled=" + remote)
                    .run(beans -> assertThat(beans).hasNotFailed()
                            .hasSingleBean(NovelCatalogSourceAdapter.class)
                            .hasSingleBean(NovelProviderController.class));
        }
    }
}
