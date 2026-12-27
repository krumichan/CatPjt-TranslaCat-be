
package jp.co.translacat.global.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.orm.jpa.persistenceunit.ManagedClassNameFilter;

/** 가계부의 기존 제외 범위와 소설 엔티티 경계를 함께 보존한다. */
@Configuration(proxyBeanMethods = false)
class CatalogFilter {
    // 일본어 사전은 이관 대상이 아니므로 명시한 다섯 패키지에만 적용한다.
    static boolean core(String name) {
        return !name.matches("jp[.]co[.]translacat[.]domain[.]novel[.](platform|author|genre|novel|episode)[.]entity[.].+");
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            name="translacat.embedded.accountbook-enabled",havingValue="true",matchIfMissing=true)
    ManagedClassNameFilter catalogManagedClasses() {
        return CatalogFilter::core;
    }
}
