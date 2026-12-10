package jp.co.translacat.infrastructure.chat.core;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ChatCoreIdentityProperties.class)
public class ChatCoreIdentitySecurity {
    // 유효 기간 검사가 서버의 기본 시간대와 무관하도록 UTC 시계를 사용해 검증기를 등록한다.
    @Bean
    ChatCoreIdentityTokenVerifier chatCoreIdentityTokenVerifier(ChatCoreIdentityProperties properties) {
        return new ChatCoreIdentityTokenVerifier(properties, Clock.systemUTC());
    }

    // 내부 CHAT 요청을 상태 없이 처리한다. 등록된 메서드와 권한 조합만 허용하며 구성 오류는 시작 시 전파한다.
    @Bean
    @Order(1)
    SecurityFilterChain chatCoreIdentitySecurityFilterChain(HttpSecurity http, ChatCoreIdentityTokenVerifier verifier)
            throws Exception {
        // 전용 내부 namespace만 앞에서 처리한다. 기존 사용자·LL 관리자/오류 경로는 기존 chain이 계속 소유한다.
        return http.securityMatcher("/internal/v1/chat/**")
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // 필터가 부여한 권한을 라우트와 대조하고 정의되지 않은 조합은 기본 거부한다.
                .authorizeHttpRequests(requests
                        -> requests.requestMatchers(HttpMethod.POST, "/internal/v1/chat/identity")
                                .hasAuthority("chat:identity:read")
                                .requestMatchers(HttpMethod.POST, "/internal/v1/chat/accounts/lookup")
                                .hasAuthority("chat:accounts:read")
                                .requestMatchers(HttpMethod.POST, "/internal/v1/chat/relations/query")
                                .hasAuthority("chat:relations:read")
                                .requestMatchers(HttpMethod.POST, "/internal/v1/chat/push-targets/query")
                                .hasAuthority("chat:push-targets:read")
                                .requestMatchers(HttpMethod.POST, "/internal/v1/chat/push-installations/invalidate")
                                .hasAuthority("chat:push-installations:invalidate")
                                .requestMatchers(HttpMethod.POST, "/internal/v1/chat/storage/urls")
                                .hasAuthority("chat:storage:read")
                                .requestMatchers(HttpMethod.PUT, "/internal/v1/chat/storage/objects")
                                .hasAuthority("chat:storage:write")
                                .requestMatchers(HttpMethod.DELETE, "/internal/v1/chat/storage/objects")
                                .hasAuthority("chat:storage:delete")
                                .anyRequest()
                                .denyAll())
                .exceptionHandling(errors
                        -> errors.authenticationEntryPoint((request, response, error) -> response.setStatus(401))
                                .accessDeniedHandler((request, response, error) -> response.setStatus(403)))
                .addFilterBefore(new ChatCoreIdentityFilter(verifier), UsernamePasswordAuthenticationFilter.class)
                .build();
    }
}
