package jp.co.translacat.domain.user.deletion;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;

/** 명시적으로 붙인 분리 Core에서만 실제 소설 임대 증명 수신기를 바인딩한다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "novel.settlement.core-consume", name = {"enabled", "transport-enabled"}, havingValue = "true")
class CoreHistoryTransportConfiguration {
    /** Wake 전용 TLS 및 현재 독립 준비 승인과 역할별 Core 고정 공개키를 같은 소비자로 연결한다. */
    @Bean
    VerifiedNovelScopeSource.Channel novelCoreHistoryChannel(JdbcTemplate jdbc, NovelSettlement settlement,
            SslBundles bundles, @Value("${novel.settlement.core-consume.wake-port}") int wakePort,
            @Value("${novel.settlement.core-consume.runtime-policy}") String policy,
            @Value("${novel.settlement.core-consume.admission-public-key}") Path approvalPath) throws Exception {
        if (!approvalPath.isAbsolute() || !Files.isRegularFile(approvalPath) || Files.size(approvalPath) > 256) {
            throw new IllegalArgumentException("NOVEL_HISTORY_ADMISSION_AUTHORITY");
        }
        var approval = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Files.readAllBytes(approvalPath)));
        if (!settlement.separateAdmissionAuthority(approval)) {
            throw new IllegalArgumentException("NOVEL_HISTORY_ADMISSION_AUTHORITY");
        }
        var transport = new CoreHistoryTransport(jdbc, settlement, wakePort,
                bundles.getBundle("novel-core-wake").createSslContext(), policy, approval, Clock.systemUTC());
        var authorities = settlement.rangeAuthorities();
        return new LiveRosterChannel(authorities, authorities.get(ScopedNovelEvidence.Owner.GO), transport);
    }
}
