package jp.co.translacat.global.config;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** 공용 예약 소유자가 바뀌면 이전 세대의 신규 추론을 차단한다. */
@Component
@ConditionalOnProperty(prefix = "translacat.screen-server", name = "enabled", havingValue = "true")
public final class ScreenServerOwner {
    private final RuntimeActivity activity;
    private final boolean standalone;

    // 전용 인스턴스는 공용 예약이 꺼져 있고 명시적으로 지정했을 때만 허용한다.
    ScreenServerOwner(Environment environment, ObjectProvider<RuntimeActivity> activity) {
        this.activity = activity.getIfAvailable();
        this.standalone = environment.getProperty("translacat.screen-server.dedicated", Boolean.class, false)
                && !environment.getProperty("translacat.runtime.scheduling-enabled", Boolean.class, true);
    }

    /**
     * 현재 인스턴스가 파일 잠금 획득을 시도할 수 있는지 확인한다.
     *
     * @return 관리형 소유권이 없거나 읽을 수 없으면 전용 인스턴스에서만 true
     */
    public boolean allowed() {
        return activity == null ? standalone : activity.counts().ownership() == RuntimeActivity.Ownership.OWNED;
    }
}
