package jp.co.translacat.domain.cameratranslation;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** OCR 대기가 다른 업무의 스케줄러를 점유하지 않게 한다. */
@Configuration(proxyBeanMethods = false)
class CameraOcrScheduling {
    /** Spring에 기본 실행기와 분리된 단일 OCR 실행기를 등록한다. 취소된 타이머는 실행 대기열에서 제거한다. */
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler cameraOcrScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("camera-ocr-");

        // 취소된 예약은 다음 실행까지 기다리지 않고 큐에서 해제한다.
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }
}
