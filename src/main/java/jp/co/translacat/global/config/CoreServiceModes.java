package jp.co.translacat.global.config;

import org.springframework.core.env.Environment;

/** 서비스별 공개 요청과 기존 데이터 정리 의무를 구분한다. 설정이 없는 기존 배포는 모두 활성이다. */
public record CoreServiceModes(Mode chat, Mode ll) {
    /** ABSENT는 데이터와 미완료 작업이 없는 서비스만 사용한다. */
    public enum Mode { ACTIVE, CLEANUP_ONLY, ABSENT }

    /** 스캔 단계와 탈퇴 접수 단계가 같은 설정을 해석한다. 잘못된 값은 기동 시 거부한다. */
    public static CoreServiceModes from(Environment environment) {
        return new CoreServiceModes(
                environment.getProperty("translacat.services.chat", Mode.class, Mode.ACTIVE),
                environment.getProperty("translacat.services.ll", Mode.class, Mode.ACTIVE));
    }

    /** 비활성화 이후에도 정리 전용 모드에서는 기존처럼 완료 응답을 요구한다. */
    public boolean absent(String service) {
        return ("CHAT".equals(service) && chat == Mode.ABSENT) || ("LL".equals(service) && ll == Mode.ABSENT);
    }
}
