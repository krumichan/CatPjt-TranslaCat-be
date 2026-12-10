package jp.co.translacat.infrastructure.client.ai.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

@Configuration
public class AiExecutorConfig {
    /** AI 배치를 병렬 처리할 전용 executor를 만들어 워커 수와 대기열 상한을 적용한 뒤 반환한다. */
    @Bean(name = "aiExecutor")
    public Executor aiExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(10); // 기본 풀 사이즈
        executor.setMaxPoolSize(20); // 최대 풀 사이즈
        executor.setQueueCapacity(100); // 대기열 길이
        executor.setThreadNamePrefix("AI-Thread-"); // 스레드명 조정

        // 대기열·워커 이름과 동시 실행 범위를 확정한 뒤 실행기를 초기화한다.
        executor.initialize();
        return executor;
    }
}
