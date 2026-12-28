package jp.co.translacat;

import jp.co.translacat.global.config.OptionalServiceFilter;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurationExcludeFilter;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.retry.annotation.EnableRetry;

@EnableRetry

@org.springframework.boot.autoconfigure.domain.EntityScan(basePackages = {"jp.co.translacat","catalog"})
@SpringBootApplication
@ComponentScan(excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = {
        TypeExcludeFilter.class, AutoConfigurationExcludeFilter.class, OptionalServiceFilter.class
}))
public class TranslacatApplication {
    public static void main(String[] args) {
        SpringApplication.run(TranslacatApplication.class, args);
    }
}
