package jp.co.translacat.domain.board;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
class BoardSchedulerConfiguration {
    // 번역 provider 대기를 다른 예약 작업과 분리하는 게시판 전용 스케줄러를 등록한다.
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler boardTranslationScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("board-translation-");
        return scheduler;
    }
}
