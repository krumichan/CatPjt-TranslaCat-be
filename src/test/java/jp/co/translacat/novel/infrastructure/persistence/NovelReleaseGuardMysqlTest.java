package jp.co.translacat.novel.infrastructure.persistence;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** MySQL のテーブル配置と移管状態に対する、分離前のストア起動条件を検証する。 */
@EnabledIfEnvironmentVariable(named = "NOVEL_RELEASE_TEST_MYSQL_PORT", matches = "[0-9]+")
class NovelReleaseGuardMysqlTest {
    private static final String GENERATION = "2d46d2b4-6b61-45ac-bac1-44fbc9455ee3";
    private JdbcTemplate jdbc;

    /** ジョブ専用の試験スキーマで、各ケースを制御表のない旧配置から開始する。 */
    @BeforeEach
    void prepare() {
        String port = System.getenv("NOVEL_RELEASE_TEST_MYSQL_PORT");
        var source = new DriverManagerDataSource(
                "jdbc:mysql://127.0.0.1:" + port + "/analysis_jobs_test?sslMode=REQUIRED",
                "analysis_test", "analysis-test-only");
        jdbc = new JdbcTemplate(source);

        jdbc.execute("DROP TABLE IF EXISTS novel_gate, novel_expected, novel_part_proof, "
                + "novel_source_revision, novel_source_current, novel_shared_audio_publication");
        createLocalTables();
    }

    /** 旧来の起動は通し、一部だけ消えた配置や異なるストレージエンジンは拒否する。 */
    @Test
    void unregisteredInstallationRequiresAllThreeInnoDbTables() {
        assertThat(NovelReleaseGuard.checked(jdbc, "", "")).isSameAs(jdbc);
        assertThat(NovelReleaseGuard.checked(jdbc, "true", "")).isSameAs(jdbc);

        jdbc.execute("DROP TABLE novel_shared_audio_publication");
        assertThatThrownBy(() -> NovelReleaseGuard.checked(jdbc, "true", ""))
                .hasMessage("NOVEL_RELEASE_CONFIGURATION");
        jdbc.execute("CREATE TABLE novel_shared_audio_publication (id INT PRIMARY KEY) ENGINE=MyISAM");
        assertThatThrownBy(() -> NovelReleaseGuard.checked(jdbc, "true", ""))
                .hasMessage("NOVEL_RELEASE_CONFIGURATION");
    }

    /** 遠隔配置では一致する世代と公開 Go を要求し、異なる設定と中間状態を拒否する。 */
    @Test
    void remoteRequiresMatchingGenerationAndGo() {
        jdbc.execute("DROP TABLE novel_source_revision, novel_source_current, novel_shared_audio_publication");
        installGate("REMOTE");

        assertThat(NovelReleaseGuard.checked(jdbc, "true", GENERATION)).isSameAs(jdbc);
        assertThatThrownBy(() -> NovelReleaseGuard.checked(jdbc, "true", ""))
                .hasMessage("NOVEL_RELEASE_CONFIGURATION");
        assertThatThrownBy(() -> NovelReleaseGuard.checked(jdbc, "true",
                "1d46d2b4-6b61-45ac-bac1-44fbc9455ee3")).hasMessage("NOVEL_RELEASE_HOLD");
        assertThatThrownBy(() -> NovelReleaseGuard.checked(jdbc, "false", GENERATION))
                .hasMessage("NOVEL_RELEASE_HOLD");

        jdbc.update("UPDATE novel_gate SET owner_drained=1 WHERE id=1");
        assertThatThrownBy(() -> NovelReleaseGuard.checked(jdbc, "true", GENERATION))
                .hasMessage("NOVEL_RELEASE_HOLD");
    }

    /** 物理復帰後も Go を維持し、内蔵経路は明示的に承認された場合だけ起動できる。 */
    @Test
    void homeAndEmbeddedAdoptionRemainSeparate() {
        installGate("HOME");
        assertThat(NovelReleaseGuard.checked(jdbc, "true", GENERATION)).isSameAs(jdbc);
        assertThatThrownBy(() -> NovelReleaseGuard.checked(jdbc, "false", GENERATION))
                .hasMessage("NOVEL_RELEASE_HOLD");

        jdbc.update("UPDATE novel_gate SET phase='HOME_EMBEDDED' WHERE id=1");
        assertThat(NovelReleaseGuard.checked(jdbc, "false", GENERATION)).isSameAs(jdbc);
        assertThatThrownBy(() -> NovelReleaseGuard.checked(jdbc, "true", GENERATION))
                .hasMessage("NOVEL_RELEASE_HOLD");
    }

    // 起動検査は列のデータを読み取らないため、対象名とエンジンだけを再現する。
    private void createLocalTables() {
        jdbc.execute("CREATE TABLE novel_source_revision (id INT PRIMARY KEY) ENGINE=InnoDB");
        jdbc.execute("CREATE TABLE novel_source_current (id INT PRIMARY KEY) ENGINE=InnoDB");
        jdbc.execute("CREATE TABLE novel_shared_audio_publication (id INT PRIMARY KEY) ENGINE=InnoDB");
    }

    // 現在の親世代と移管状態を持つ、独立した制御表を試験用に登録する。
    private void installGate(String phase) {
        jdbc.execute("""
                CREATE TABLE novel_gate (id INT PRIMARY KEY, generation CHAR(36) NOT NULL,
                    phase VARCHAR(25) NOT NULL, owner_drained BOOLEAN NOT NULL, metadata_approved BOOLEAN NOT NULL)
                ENGINE=InnoDB
                """);
        jdbc.execute("CREATE TABLE novel_expected (id INT PRIMARY KEY) ENGINE=InnoDB");
        jdbc.execute("CREATE TABLE novel_part_proof (id INT PRIMARY KEY) ENGINE=InnoDB");
        jdbc.update("INSERT INTO novel_gate VALUES (1, ?, ?, FALSE, FALSE)", GENERATION, phase);
    }
}
