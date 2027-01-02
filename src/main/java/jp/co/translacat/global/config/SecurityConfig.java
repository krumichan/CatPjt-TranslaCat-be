package jp.co.translacat.global.config;

import jakarta.servlet.http.HttpServletResponse;
import jp.co.translacat.global.logging.ApiLoggingFilter;
import jp.co.translacat.global.security.JwtFilter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.AnyRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * Spring Security 설정 클래스.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {
    private static final RequestMatcher NOVEL_API_REQUESTS = novelApiRequests();
    private static final RequestMatcher CAMERA_TRANSLATION_REQUESTS = cameraTranslationRequests();

    // 카메라 번역과 OCR 작업에 공개 계약의 인증 응답을 적용한다.
    private static RequestMatcher cameraTranslationRequests() {
        PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
        return new OrRequestMatcher(paths.matcher("/api/v1/screen-translation/**"),
                paths.matcher("/api/v1/image-translation/translations"),
                paths.matcher("/api/v1/image-translation/ocr-jobs/**"));
    }

    // 인증 필터에서 거부될 때도 앱이 서버 본문 형식을 해석할 수 있게 한다.
    private static void writePersonalTranslationAuthRequired(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.getWriter().write("""
                {"resultCode":401,"message":"Unauthorized","body":{"errorCode":"AUTH_REQUIRED"}}
                """);
    }

    private static RequestMatcher novelApiRequests() {
        PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();

        return new OrRequestMatcher(paths.matcher("/api/v1/platforms/**"),
                paths.matcher("/api/v1/{platformCode}/genres/**"), paths.matcher("/api/v1/{platformCode}/ranking/**"),
                paths.matcher("/api/v1/{platformCode}/novels/**"),
                paths.matcher("/api/v1/{platformCode}/{novelIdentifier}/episodes/**"),
                paths.matcher("/api/v1/{platformCode}/search/novels/**"), paths.matcher("/api/v1/dictionary/**"),
                paths.matcher("/api/v1/recent/**"));
    }

    @Value("${cors.allowed-origin}") private List<String> allowedOrigin;

    /**
     * JWT 인증/인가 필터
     * - 모든 요청 전에 JWT 토큰을 검증
     */
    private final JwtFilter jwtFilter;

    private final ApiLoggingFilter loggingFilter;

    /**
     * SecurityFilterChain Bean 등록
     * - CSRF 비활성화
     * - swagger, user register, login 경로는 인증 없이 허용
     * - 나머지 경로는 인증 필요
     * - 세션을 사용하지 않는 Stateless 설정
     * - JWT 필터를 UsernamePasswordAuthenticationFilter 앞에 적용
     *
     * @param http                  HttpSecurity 객체
     * @param authenticationManager AuthenticationManager Bean
     * @return SecurityFilterChain 구성 객체
     * @throws Exception Security 설정 중 예외 발생 가능
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, AuthenticationManager authenticationManager)
            throws Exception {
        return http.cors(corsConfigurer -> corsConfigurer.configurationSource(this.corsConfigurationSource()))
                .csrf(AbstractHttpConfigurer::disable) // CSRF 비활성화 (REST API 사용 시 필요)
                .authenticationManager(authenticationManager) // AuthenticationManager 설정
                .authorizeHttpRequests(request
                        -> request // URL별 접근 권한 설정
                                .requestMatchers(NOVEL_API_REQUESTS)
                                .hasRole("ADMIN")
                                .requestMatchers("/api/v1/admin/**")
                                .hasRole("ADMIN")
                                // 익명 PKCE 생성·교환 경로보다 현재 로그인 사용자의 명시적 승인을 먼저 보호한다.
                                .requestMatchers(HttpMethod.POST, "/api/v1/auth/mobile/authorize")
                                .authenticated()
                                .requestMatchers(
                                        HttpMethod.POST, "/api/v1/auth/mobile/requests", "/api/v1/auth/mobile/exchange")
                                .permitAll()
                                .requestMatchers(HttpMethod.POST, "/api/v1/auth/password-reset/challenges",
                                        "/api/v1/auth/password-reset/verify", "/api/v1/auth/password-reset/complete")
                                .permitAll()
                                // 폐기한 로그인 대신 사전 저장한 256비트 receipt로 이 요청의 상태만 확인한다.
                                .requestMatchers(HttpMethod.POST, "/api/v1/account-deletion/status")
                                .permitAll()
                                // 가계부 내부 디렉터리의 서비스 방향 키는 해당 컨트롤러에서 검증한다.
                                .requestMatchers(HttpMethod.GET, "/internal/v1/accountbook/accounts/{id}",
                                        "/internal/v1/accountbook/accounts/{id}/status",
                                        "/internal/v1/accountbook/accounts/by-public-id/{publicId}")
                                .permitAll()
                                .requestMatchers(HttpMethod.POST, "/internal/v1/accountbook/analysis-notifications")
                                .permitAll()
                                // 내부 공급자의 각 경로가 호출 방향에 맞는 서비스 키를 확인한다.
                                .requestMatchers(HttpMethod.GET, "/internal/v1/novel-provider/metadata",
                                        "/internal/v1/novel-provider/source/**",
                                        "/internal/v1/novel-provider/wav/profiles/*")
                                .permitAll()
                                .requestMatchers(HttpMethod.POST, "/internal/v1/novel-provider/translation",
                                        "/internal/v1/novel-provider/wav/speech", "/internal/v1/novel-provider/ruby")
                                .permitAll()
                                // 두 웹툰 자산 전송 경로는 동작·객체·만료를 묶은 서명을 검증한다.
                                .requestMatchers(HttpMethod.PUT, "/api/v1/image-translation/jobs/*/files/*/upload")
                                .permitAll()
                                .requestMatchers(HttpMethod.GET, "/api/v1/image-translation/jobs/*/files/*/original")
                                .permitAll()
                                // 외부 AI는 계획별 capability로 인증하며 나머지 계획 관리는 계정 인증을 요구한다.
                                .requestMatchers(HttpMethod.POST, "/api/v1/language-learning/web-ai/external/prompt",
                                        "/api/v1/language-learning/web-ai/external/results")
                                .permitAll()
                                .requestMatchers("/api/v1/auth/register", "/api/v1/auth/login",
                                        "/api/v1/auth/email/challenges", "/api/v1/auth/email/verify",
                                        "/api/v1/auth/token/refresh", "/api/v1/auth/social/**", "/api/v1/health",
                                        "/api/v1/voice/sessions/*/channels/*/stream", "/ws/chat", "/ws/chat/**",
                                        "/swagger-ui/**", "/v3/api-docs/**", "/swagger-resources/**",
                                        "/swagger-ui.html")
                                .permitAll() // 위 경로는 인증 없이 접근 허용
                                .anyRequest()
                                .authenticated()) // 나머지 경로는 인증 필요
                // 비밀번호 확인은 시도 제한이 있는 로그인 API로만 받는다.
                .httpBasic(AbstractHttpConfigurer::disable)
                .exceptionHandling(exception
                        -> exception
                                .defaultAuthenticationEntryPointFor(
                                        (request, response, authException)
                                                -> writePersonalTranslationAuthRequired(response),
                                        PathPatternRequestMatcher.withDefaults()
                                                .matcher("/api/v1/wordbook/entries/**"))
                                .defaultAuthenticationEntryPointFor(
                                        (request, response, authException)
                                                -> response.setStatus(HttpServletResponse.SC_NOT_FOUND),
                                        NOVEL_API_REQUESTS)
                                .defaultAuthenticationEntryPointFor(
                                        (request, response, authException)
                                                -> writePersonalTranslationAuthRequired(response),
                                        CAMERA_TRANSLATION_REQUESTS)
                                .defaultAuthenticationEntryPointFor(
                                        (request, response, authException)
                                                -> response.setStatus(HttpServletResponse.SC_UNAUTHORIZED),
                                        AnyRequestMatcher.INSTANCE)
                                .defaultAccessDeniedHandlerFor(
                                        (request, response, accessDeniedException)
                                                -> response.setStatus(HttpServletResponse.SC_NOT_FOUND),
                                        NOVEL_API_REQUESTS)
                                // 인증된 비관리자의 거부가 익명 /error 재진입에서 401로 바뀌지 않게 한다.
                                .defaultAccessDeniedHandlerFor(
                                        (request, response, accessDeniedException)
                                                -> response.setStatus(HttpServletResponse.SC_FORBIDDEN),
                                        PathPatternRequestMatcher.withDefaults().matcher(
                                                "/api/v1/admin/language-learning/**"))
                                .defaultAccessDeniedHandlerFor(new AccessDeniedHandlerImpl(),
                                        AnyRequestMatcher.INSTANCE))
                .sessionManagement(session
                        -> session.sessionCreationPolicy(
                                SessionCreationPolicy.STATELESS)) // 세션을 사용하지 않는 Stateless 정책 설정
                .addFilterBefore(jwtFilter,
                        UsernamePasswordAuthenticationFilter
                                .class) // JWT 필터를 UsernamePasswordAuthenticationFilter 앞에 적용
                .addFilterAfter(loggingFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    //  // Spring Security의 유저 정보를 하드코딩으로 작성할 때 사용.
    //    @Bean
    //    public UserDetailsService userDetailsService() {
    //
    //        UserDetails user1 = User
    //                .withDefaultPasswordEncoder()
    //                .username("default_user1")
    //                .password("default_password1")
    //                .roles("USER")
    //                .build();
    //
    //        UserDetails user2 = User
    //                .withDefaultPasswordEncoder()
    //                .username("default_user2")
    //                .password("default_password2")
    //                .roles("ADMIN")
    //                .build();
    //
    //        return new InMemoryUserDetailsManager(user1, user2);
    //    }

    /**
     * PasswordEncoder Bean 등록
     * - BCrypt를 사용하여 비밀번호 해싱
     * - 암호화 강도(strength) 12 적용
     *
     * @return BCryptPasswordEncoder 인스턴스
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    /**
     * AuthenticationManager Bean 등록
     * - AuthenticationConfiguration에서 AuthenticationManager를 가져와 Bean으로 등록
     *
     * @param config AuthenticationConfiguration 객체
     * @return AuthenticationManager 인스턴스
     * @throws Exception
     */
    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration config) throws Exception {
        return config.getAuthenticationManager();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOriginPatterns(allowedOrigin);
        configuration.setAllowedMethods(
                Arrays.asList("GET", "POST", "DELETE", "PUT", "PATCH", "HEAD", "OPTION", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("*"));
        configuration.setAllowCredentials(true);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
