package jp.co.translacat.domain.user.deletion;

import com.sun.net.httpserver.HttpsServer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 명시적으로 활성화한 설치만 별도 mTLS 로컬 소켓을 연다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "novel.settlement.core-consume.enabled", havingValue = "true")
class NovelConsumeListener {
    /** Go 수신을 별도로 구성했을 때만 신규 소비를 보낸다. 상태 수신은 독립하여 복구할 수 있다. */
    @Bean
    @ConditionalOnProperty(name = "novel.settlement.core-consume.wake-port")
    NovelCoreConsume.Wake novelCoreConsumeWake(SslBundles bundles,
            @Value("${novel.settlement.core-consume.wake-port}") int port) {
        return new NovelConsumeWake(port, bundles.getBundle("novel-core-wake").createSslContext());
    }

    /** 응답용·전송용 키와 TLS 컨텍스트 각각의 주입이 실패하면 새 수신을 시작하지 않는다. */
    @Bean(destroyMethod = "close")
    Listening novelCoreConsumeListener(RegisteredDeletionFinalization coordinator, SslBundles bundles,
            @Value("${novel.settlement.core-consume.port}") int port,
            @Value("${novel.settlement.core-consume.go-peer}") Path peer,
            @Value("${novel.settlement.core-consume.go-dispatch}") Path dispatch,
            @Value("${novel.settlement.core-consume.core-completion}") Path completion,
            org.springframework.beans.factory.ObjectProvider<CoreCustodyApproval> custody) throws Exception {
        if (port < 1024 || port > 65535) {
            throw new IllegalArgumentException("Invalid Core consume port");
        }
        var keys = KeyFactory.getInstance("Ed25519");
        var peerKey = keys.generatePublic(new X509EncodedKeySpec(Files.readAllBytes(peer)));
        var dispatchKey = keys.generatePublic(new X509EncodedKeySpec(Files.readAllBytes(dispatch)));
        var completionKey = keys.generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(completion)));
        var check = Signature.getInstance("Ed25519");
        check.initSign(completionKey);
        var challenge = new byte[] {1};
        check.update(challenge);
        var seal = check.sign();
        for (var remote : java.util.List.of(peerKey, dispatchKey)) {
            check.initVerify(remote);
            check.update(challenge);
            if (check.verify(seal)) {
                throw new IllegalArgumentException("Core completion requires a dedicated key");
            }
        }

        var pool = new ThreadPoolExecutor(2, 4, 20, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8));
        try {
            var tls = bundles.getBundle("novel-core-consume").createSslContext();
            var wire = new NovelConsumeWire(coordinator.novelConsume(), peerKey, dispatchKey, completionKey, Clock.systemUTC());
            return new Listening(wire.listen(port, tls, pool, custody.getIfUnique()), pool);
        } catch (Exception failure) {
            pool.shutdownNow();
            throw failure;
        }
    }

    /** 애플리케이션을 내릴 때 새 요청을 차단하고 소유한 스레드를 정리한다. */
    record Listening(HttpsServer server, ThreadPoolExecutor pool) implements AutoCloseable {
        @Override
        public void close() {
            server.stop(1);
            pool.shutdownNow();
        }
    }
}
