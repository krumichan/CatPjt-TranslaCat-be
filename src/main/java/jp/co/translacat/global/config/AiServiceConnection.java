package jp.co.translacat.global.config;

import org.springframework.core.env.Environment;

/** 선택한 AI 연결만 읽는다. 비활성 주소와 자격 증명은 다른 연결에 재사용하지 않는다. */
public record AiServiceConnection(String url, String key, boolean enabled) {
    /** 공용 연결을 명시적으로 끈 경우에만 기존 필수 설정의 조회를 생략한다. */
    public static AiServiceConnection shared(Environment environment) {
        if (!enabled(environment)) {
            return new AiServiceConnection("", "", false);
        }

        return new AiServiceConnection(environment.getRequiredProperty("ai-server.url"),
                environment.getRequiredProperty("ai-server.api-key"), true);
    }

    /** AI 전체를 분리하면 하위 클라이언트도 기동 시 자격을 읽거나 요청을 전송하지 않는다. */
    public static boolean enabled(Environment environment) {
        return environment.getProperty("translacat.ai.enabled", Boolean.class, true);
    }

    /** 진단 로그에는 연결 상태만 남긴다. */
    @Override
    public String toString() {
        return "AI connection enabled=" + enabled;
    }
}
