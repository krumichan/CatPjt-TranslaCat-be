package jp.co.translacat;

import jp.co.translacat.novel.infrastructure.persistence.NovelAudioAssetStore;
import jp.co.translacat.novel.infrastructure.persistence.NovelStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@ActiveProfiles("test")
@SpringBootTest
class TranslacatApplicationTests {
    // H2 の全体起動では MySQL 専用ストアを代替する。実テーブルの判定は NovelReleaseGuardMysqlTest で検証する。
    @MockitoBean NovelStore novelStore;
    @MockitoBean NovelAudioAssetStore novelAudioAssetStore;

    /** 隔離された試験プロファイルでアプリケーションの起動を確認する。 */
    @Test
    void contextLoads() {
    }
}
