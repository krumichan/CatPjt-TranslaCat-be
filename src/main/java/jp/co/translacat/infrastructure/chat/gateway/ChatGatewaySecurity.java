package jp.co.translacat.infrastructure.chat.gateway;

import jp.co.translacat.global.logging.ApiLoggingFilter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfigurationSource;

@Configuration(proxyBeanMethods = false)

public class ChatGatewaySecurity {
    // CHAT HTTP와 WebSocket 경로를 전용 체인에 연결한다. 빌더 설정 오류는 서버 시작에 전파한다.
    @Bean
    @Order(2)
    SecurityFilterChain chatGatewaySecurityFilterChain(HttpSecurity http, ChatGatewayProperties properties,
            ChatGatewayTarget target, ChatGatewayTokenIssuer issuer, ChatGatewayUserAuthenticator authenticator,
            @Qualifier("corsConfigurationSource") CorsConfigurationSource corsConfigurationSource,
            ApiLoggingFilter logging) throws Exception {
        return http
                .securityMatcher("/api/v1/chat/**", "/api/v1/admin/chat/**", "/api/v1/users/me/chat-language-settings",
                        "/ws/chat", "/ws/chat/**")
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // HTTP는 현재 계정과 역할을 여기서 검사하고, WebSocket 계정 확인은 연결 프레임을 받은 뒤 진행한다.
                .authorizeHttpRequests(requests
                        -> requests.requestMatchers("/ws/chat", "/ws/chat/**")
                                .permitAll()
                                .requestMatchers("/api/v1/admin/chat/**")
                                .hasRole("ADMIN")
                                .anyRequest()
                                .authenticated())
                .exceptionHandling(errors
                        -> errors.authenticationEntryPoint((request, response, error) -> response.setStatus(401))
                                .accessDeniedHandler((request, response, error) -> response.setStatus(403)))
                // 본문 중계는 AuthorizationFilter 뒤에 배치해 인가 실패 요청이 상류에 전달되지 않게 한다.
                .addFilterBefore(
                        new ChatGatewayAuthenticationFilter(authenticator), UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(logging, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(new ChatGatewayForwardingFilter(properties, target, issuer), AuthorizationFilter.class)
                .build();
    }
}
