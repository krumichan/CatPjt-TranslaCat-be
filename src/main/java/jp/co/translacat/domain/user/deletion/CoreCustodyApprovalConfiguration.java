package jp.co.translacat.domain.user.deletion;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;

/** 명시한 분리 설치에서만 Core 승인 권한을 현재 원장에 연결한다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = {"novel.release.successor-custody",
        "novel.settlement.core-consume.enabled", "novel.settlement.core-consume.custody-approval.enabled"},
        havingValue = "true")
class CoreCustodyApprovalConfiguration {
    /** 기존 Core 키와 다른 승인 역할의 공개 키만 설정에서 읽는다. */
    @Bean
    CoreCustodyApproval novelCoreCustodyApproval(JdbcTemplate jdbc, AccountDeletionStore store,
            RegisteredDeletionFinalization coordinator, NovelSettlement settlement, PlatformTransactionManager manager,
            @Value("${novel.settlement.core-consume.custody-approval.permit-public-key}") Path permit,
            @Value("${novel.settlement.core-consume.admission-public-key}") Path admission) throws Exception {
        var key = roleKey(permit);
        if (key.equals(roleKey(admission)) || !settlement.separateAdmissionAuthority(key)) {
            throw new IllegalArgumentException("NOVEL_CUSTODY_PERMIT_AUTHORITY");
        }
        return new CoreCustodyApproval(jdbc, store, coordinator, settlement, key, manager, Clock.systemUTC());
    }

    // 보호된 설정에서 정확한 DER 공개키만 읽는다.
    private static java.security.PublicKey roleKey(Path path) throws Exception {
        if (!path.isAbsolute() || !Files.isRegularFile(path) || Files.size(path) > 256) {
            throw new IllegalArgumentException("NOVEL_CUSTODY_PERMIT_AUTHORITY");
        }
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Files.readAllBytes(path)));
    }
}
