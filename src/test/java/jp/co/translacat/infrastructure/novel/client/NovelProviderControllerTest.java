package jp.co.translacat.infrastructure.novel.client;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import jp.co.translacat.novel.application.NovelExecutionSettings;
import jp.co.translacat.novel.application.NovelPorts;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.SourceEpisode;
import jp.co.translacat.novel.infrastructure.japanese.NovelRubyFormatter;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 本番資格やネットワークを使わず、Go から呼ぶサービス方向の境界を確認する。 */
class NovelProviderControllerTest {
    private static final String SOURCE_KEY = "s".repeat(40);
    private static final String TRANSLATION_KEY = "t".repeat(40);
    private static final String WAV_KEY = "w".repeat(40);
    private static final String ROOT = "/internal/v1/novel-provider";
    private final NovelPorts.Source source = mock(NovelPorts.Source.class);
    private final NovelPorts.Ai ai = mock(NovelPorts.Ai.class);
    private final org.springframework.test.web.servlet.MockMvc http = MockMvcBuilders
            .standaloneSetup(new NovelProviderController(source, mock(NovelCatalogSourceAdapter.class), ai,
                    mock(NovelExecutionSettings.class), mock(NovelRubyFormatter.class), new ObjectMapper(),
                    SOURCE_KEY, TRANSLATION_KEY, WAV_KEY))
            .build();

    /** 原文の資格は翻訳の入力を受け付ける権限を持たない。 */
    @Test
    void rejectsSourceCredentialBeforeReadingTranslationCommand() throws Exception {
        // 構文不正の本文でも先に資格が拒否され、実際の供給者まで到達しない。
        http.perform(post(ROOT + "/translation").header("X-API-KEY", SOURCE_KEY)
                        .contentType("application/json").content("{"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(source, ai);
    }

    /** 原文取得では既存の媒体識別子と版をそのまま返す。 */
    @Test
    void returnsSourceOnlyToItsDedicatedCredential() throws Exception {
        var key = new EpisodeKey("syosyetu", "n1234ab", "1");
        var episode = new SourceEpisode("fixture-revision", "fixture-segmentation", "本文", null, null, List.of());
        when(source.fetch(key)).thenReturn(episode);
        String route = ROOT + "/source/syosetu/n1234ab/episodes/1";

        http.perform(get(route).header("X-API-KEY", WAV_KEY)).andExpect(status().isUnauthorized());
        http.perform(get(route).header("X-API-KEY", SOURCE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value("fixture-revision"))
                .andExpect(jsonPath("$.title").value("本文"));
    }

}
