package jp.co.translacat.domain.cameratranslation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 내장 캡처가 작업을 소유할 때만 폴링한다. 탈퇴 처리기는 별도로 유지한다. */
@Component
@ConditionalOnProperty(prefix = "translacat.embedded", name = "capture-enabled",
        havingValue = "true", matchIfMissing = true)
class CameraOcrWorker {
    private final CameraOcrJobs jobs;

    CameraOcrWorker(CameraOcrJobs jobs) {
        this.jobs = jobs;
    }

    // 원래의 전용 스케줄러에서 작업을 하나씩 인수한다.
    @Scheduled(scheduler = "cameraOcrScheduler", fixedDelayString = "${camera-translation.poll-ms:500}",
            initialDelay = 1_000)
    void poll() {
        jobs.run();
    }

    // 키가 없는 환경에서도 내장 서비스 소유의 만료 작업은 정리한다.
    @Scheduled(scheduler = "cameraOcrScheduler", fixedDelay = 10_000, initialDelay = 1_000)
    void expireWithoutKey() {
        jobs.expireWithoutKey();
    }
}
