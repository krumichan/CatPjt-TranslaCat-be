package jp.co.translacat.domain.documenttranslation;

import jp.co.translacat.domain.user.deletion.AccountDataLifecycleAccess;
import jp.co.translacat.global.security.JWTService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Path;

/** 문서 프로세스용 설정이다. 일반 BE의 구성 스캔에서는 가져오지 않는다. */
@Import({
        AccountDataLifecycleAccess.class,
        DocumentObjectWrites.class,
        DocumentStorageAccess.class,
        DocumentAccountCleanup.class,
        DocumentTranslationConfiguration.class,
        DocumentTranslationController.class,
        DocumentWorkerSecurity.class
})
public class DocumentWorkerConfiguration {

    // workspace 생성과 이전 DB 작업 무효화 전에 커널 설정부터 검사한다.
    @Bean
    static BeanFactoryPostProcessor enforceNoSwapBeforeWorkspace() {
        return beans -> beans.getBeanDefinition("documentTransientFiles").setDependsOn("documentNoSwapPolicy");
    }

    // 작업 저장소가 열리기 전에 별도 프로세스의 Linux 메모리 계약을 검증한다.
    @Bean
    static DocumentNoSwapPolicy documentNoSwapPolicy(
            @Value("${translacat.document-translation.enabled:false}") boolean enabled,
            @Value("${translacat.document-translation.temporary-directory:}") String configured,
            Environment environment) throws IOException {
        if (!enabled || configured.isBlank()
                || !"volatile".equals(environment.getProperty("translacat.document-translation.runtime-profile"))) {
            throw new IllegalStateException("Document worker requires its dedicated volatile workspace");
        }
        return DocumentNoSwapPolicy.verify(Path.of(configured));
    }

    // 새 signing key를 만들지 않고 기존 계정 access token의 용도·서명 검증을 재사용한다.
    @Bean
    JWTService documentJwtService(@Value("${jwt.token.secret-key}") String key,
            @Value("${jwt.token.expired.access}") long accessExpiry,
            @Value("${jwt.token.expired.refresh}") long refreshExpiry) {
        return new JWTService(key, accessExpiry, refreshExpiry);
    }

    // 도메인 삭제 조회와 파일 소유권 검사는 문서 프로세스의 JDBC 계정으로 수행한다.
    @Bean
    DocumentWorkspaceDeletionWorker documentWorkspaceDeletionWorker(JdbcTemplate jdbc, DocumentAccountCleanup cleanup) {
        return new DocumentWorkspaceDeletionWorker(jdbc, cleanup);
    }
}
