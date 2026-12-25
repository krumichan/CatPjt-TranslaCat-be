package jp.co.translacat.global.config;

import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.core.type.filter.TypeFilter;

/** 중단한 서비스의 공개 입구와 클라이언트를 함께 제외해 다른 서비스의 기동과 분리한다. */
public final class OptionalServiceFilter implements TypeFilter, EnvironmentAware {
    private CoreServiceModes modes;

    @Override
    public void setEnvironment(Environment environment) {
        modes = CoreServiceModes.from(environment);
    }

    @Override
    public boolean match(MetadataReader reader, MetadataReaderFactory factory) {
        String type = reader.getClassMetadata().getClassName();
        if (modes.chat() != CoreServiceModes.Mode.ACTIVE
                && (type.startsWith("jp.co.translacat.infrastructure.chat.")
                || type.equals("jp.co.translacat.domain.user.pushinstallation.PushInstallationInternalController"))) {
            return true;
        }

        // 언어학습 세션과 별도 콘텐츠 서비스인 domain.listening은 서로 다른 소유자다.
        return modes.ll() != CoreServiceModes.Mode.ACTIVE
                && (type.startsWith("jp.co.translacat.domain.languagelearning.")
                || type.startsWith("jp.co.translacat.infrastructure.languagelearning."));
    }
}
