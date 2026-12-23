package jp.co.translacat.domain.languagelearning.setting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Java/JPA의 이전 Settings 저장 경로를 다시 추가하지 못하게 하는 가벼운 소스 경계 검사다.
 */
class SettingsCutoverArchitectureTest {
    private final Path root = Path.of("src/main/java/jp/co/translacat");

    // 기존 설정 서비스·저장소 이름과 JPA 테이블 매핑이 제품 Java에 남지 않았는지 확인한다.
    @Test
    void legacySettingsImplementationsAndMappingsAreGone() throws Exception {
        var forbidden = List.of("LanguageLearningUserSettingQueryService", "LanguageLearningAdminSettingQueryService",
                "ListeningPolicySettingQueryService", "LanguageLearningUserSettingRepository",
                "LanguageLearningAdminSettingRepository", "LanguageLearningUserSettingCommandService",
                "LanguageLearningAdminSettingCommandService", "LanguageLearningAdminSettingAuditRepository",
                "ListeningPolicySettingRepository");

        // 제거 목록을 확정한 뒤 모든 제품 Java를 확인한다. 소스 참조와 별도로 매핑 문자열도 남아 있을 수 있다.
        try (var paths = Files.walk(root)) {
            for (Path path : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
                String text = Files.readString(path);
                for (String name : forbidden)
                    assertFalse(text.contains(name), path + " still uses " + name);
                for (String table : List.of("language_learning_user_setting", "language_learning_admin_setting",
                             "language_learning_admin_setting_audit", "language_learning_listening_policy_setting")) {
                    assertFalse(text.contains("@Table(name = \"" + table + "\""), path.toString());
                }
            }
        }
    }

    // 설정 스냅샷 모델이 JPA·Spring 또는 이전 기본값 팩터리에 의존하지 않는지 검사한다.
    @Test
    void snapshotModelsHaveNoJpaOrSpringDependency() throws Exception {
        var folders = List.of(root.resolve("domain/languagelearning/setting/model"),
                root.resolve("domain/languagelearning/listening/setting/model"));
        // Git은 빈 디렉터리를 보존하지 않으므로 실제 소스 루트에서 대상 모델만 검사한다.
        try (var paths = Files.walk(root)) {
            for (Path path : paths.filter(p -> p.toString().endsWith(".java"))
                            .filter(p -> folders.stream().anyMatch(p::startsWith))
                            .toList()) {
                var text = Files.readString(path);
                assertFalse(text.contains("import jakarta.persistence."));
                assertFalse(text.contains("import org.springframework."));
                assertFalse(text.contains("createDefault("));
            }
        }
    }

    // 사용자·관리자 설정 공개 경로와 관리자 역할 검사, 실제 주체 ID 전달이 유지되는지 확인한다.
    @Test
    void externalSettingsPathsAndAdminAuthorizationRemainUnchanged() throws Exception {
        var controllers = root.resolve("domain/languagelearning/setting/controller");
        assertTrue(Files.readString(controllers.resolve("LanguageLearningSettingController.java"))
                        .contains("/api/v1/language-learning/settings"));

        // 사용자 공개 경로를 확인한 뒤 관리자 경로는 인가 선언과 주체 ID 위임을 추가로 검사한다.
        var admin = Files.readString(controllers.resolve("AdminLanguageLearningSettingController.java"));
        assertTrue(admin.contains("/api/v1/admin/language-learning/settings"));
        assertTrue(admin.contains("@PreAuthorize(\"hasRole('ADMIN')\")"));
        assertTrue(admin.contains("settingFacade.get(userPrincipal.getId())"));
    }
}
