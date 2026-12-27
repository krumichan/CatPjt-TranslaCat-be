package jp.co.translacat.global.config;

import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.core.type.filter.TypeFilter;

/** 중단한 서비스의 공개 입구와 클라이언트를 함께 제외해 다른 서비스의 기동과 분리한다. */
public final class OptionalServiceFilter implements TypeFilter, EnvironmentAware {
    private static final String CAPTURE = "jp.co.translacat.domain.cameratranslation.";
    private static final String WORDBOOK = "jp.co.translacat.domain.wordbook.";
    private CoreServiceModes modes;
    private CoreServiceModes.Mode accountbook;
    private CoreServiceModes.Mode capture;
    private CoreServiceModes.Mode wordbook;

    @Override
    public void setEnvironment(Environment environment) {
        modes = CoreServiceModes.from(environment);
        accountbook = embeddedMode(environment, "accountbook");
        capture = embeddedMode(environment, "capture");
        wordbook = embeddedMode(environment, "wordbook");
    }

    // 쓰기 기능이 살아 있거나 명시적으로 퇴역시키지 않은 서비스는 기존 탈퇴 의무를 유지한다.
    private static CoreServiceModes.Mode embeddedMode(Environment environment, String name) {
        String prefix = "translacat.embedded." + name;
        if (environment.getProperty(prefix + "-enabled", Boolean.class, true)) {
            return CoreServiceModes.Mode.ACTIVE;
        }

        return environment.getProperty(prefix + "-cleanup-enabled", Boolean.class, true)
                ? CoreServiceModes.Mode.CLEANUP_ONLY : CoreServiceModes.Mode.ABSENT;
    }

    @Override
    public boolean match(MetadataReader reader, MetadataReaderFactory factory) {
        String type = reader.getClassMetadata().getClassName();
        // 내장 기능을 끄면 탈퇴 정리에 필요한 컴포넌트만 남긴다.
        if (accountbook != CoreServiceModes.Mode.ACTIVE && ExternalAccountbookPersistence.owns(type)) {
            return accountbook == CoreServiceModes.Mode.ABSENT
                    || !type.equals("jp.co.translacat.domain.accountbook.lifecycle.LegacyAccountBookCleanup");
        }

        if (capture != CoreServiceModes.Mode.ACTIVE && type.startsWith(CAPTURE)) {
            return capture == CoreServiceModes.Mode.ABSENT
                    || !(type.equals(CAPTURE + "CameraOcrCleanup") || type.equals(CAPTURE + "CameraOcrStore"));
        }
        if (wordbook != CoreServiceModes.Mode.ACTIVE && type.startsWith(WORDBOOK)) {
            return wordbook == CoreServiceModes.Mode.ABSENT
                    || !(type.equals(WORDBOOK + "WordbookCleanup") || type.equals(WORDBOOK + "WordbookStore"));
        }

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
