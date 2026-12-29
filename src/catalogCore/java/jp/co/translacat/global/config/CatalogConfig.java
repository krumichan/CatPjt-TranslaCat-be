package jp.co.translacat.global.config;

import catalog.CoreCatalog;
import catalog.CatalogOrigins;
import catalog.CoreWrites;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.novel.infrastructure.persistence.NovelTocStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** 분리 배포물에는 소유자 설정이 필수다. 누락 시 기존 DB로 자동 회귀하지 않는다. */
@Configuration(proxyBeanMethods = false)
class CatalogConfig {
    // 앱에서 프로필이 사라졌거나 검증을 생략한 경우 쓰기 시작 전에 중단한다.
    @Bean
    catalog.Wiring bindings(Environment env, JdbcTemplate jdbc,
            @Value("${catalog.port}") int port, @Value("${catalog.origins-key}") String origins,
            @Value("${catalog.read-key}") String read, @Value("${catalog.write-key}") String write,
            @Value("${catalog.erase-key}") String erase,
            @Value("${catalog.generation}") String generation) {
        if (!env.matchesProfiles("catalog-split")
                || !"validate".equals(env.getProperty("spring.jpa.hibernate.ddl-auto"))
                || !env.getProperty("novel.detail.remote-enabled",Boolean.class,false)) {
            throw new IllegalStateException("CATALOG_PROFILE_REQUIRED");
        }
        if (!env.getProperty("novel.gateway.legacy-cleanup-enabled", Boolean.class, true)
                && (!env.getProperty("novel.gateway.native-enabled", Boolean.class, false)
                    || env.getProperty("novel.gateway.providers.enabled", Boolean.class, false))) {
            throw new IllegalStateException("NOVEL_HISTORY_LOCAL_ROUTE");
        }
        return new catalog.Wiring(jdbc,port,origins,read,write,erase,generation);
    }

    // 각 소비자의 키는 조립 단계에서만 선택한다.
    @Bean
    CoreCatalog coreCatalog(catalog.Wiring wiring) {
        return wiring.data();
    }

    @Bean
    CatalogOrigins origins(catalog.Wiring wiring) {
        return wiring.origins();
    }

    @Bean
    CoreWrites callbacks(catalog.Wiring wiring) {
        return wiring.gate();
    }

    @Bean
    @Primary
    NovelTocStore remoteToc(catalog.Wiring wiring, ObjectMapper json, PlatformTransactionManager tx) {
        return wiring.toc(json,tx);
    }
}
