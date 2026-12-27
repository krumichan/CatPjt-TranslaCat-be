package jp.co.translacat.global.config;

import jp.co.translacat.TranslacatApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.orm.jpa.persistenceunit.ManagedClassNameFilter;

import java.util.regex.Pattern;

/** 전용 가계부가 쓰기를 맡으면 Core의 엔티티 검사와 저장소 등록에서 같은 경계를 적용한다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "translacat.embedded", name = "accountbook-enabled", havingValue = "false")
@EnableJpaRepositories(basePackageClasses = TranslacatApplication.class, excludeFilters = @ComponentScan.Filter(
        type = FilterType.REGEX, pattern = ExternalAccountbookPersistence.PACKAGES))
class ExternalAccountbookPersistence {
    static final String PACKAGES = "jp\\.co\\.translacat\\.(?:domain\\.(?:accountbook|currency)|batch\\.accountbook"
            + "|infrastructure\\.client\\.exchangerate)\\..+";
    private static final Pattern OWNED = Pattern.compile(PACKAGES);

    // 별도 서비스의 신원 확인과 푸시 위임은 Core에서 제공한다.
    static boolean owns(String className) {
        return OWNED.matcher(className).matches();
    }

    // 그 밖의 모든 엔티티는 기존처럼 실제 DB와의 일치 여부를 검증한다.
    @Bean
    ManagedClassNameFilter coreManagedClasses() {
        return name -> !owns(name) && CatalogFilter.core(name);
    }
}
