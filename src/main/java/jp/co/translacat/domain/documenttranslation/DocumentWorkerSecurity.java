package jp.co.translacat.domain.documenttranslation;

import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jp.co.translacat.global.security.JWTService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/** 문서 경로에만 기존 계정 및 세션 계약을 JDBC로 적용한다. */
public class DocumentWorkerSecurity {

    // 일반 API나 기본 로그인 필터를 올리지 않고 문서 Authorization과 CORS만 처리한다.
    @Bean
    SecurityFilterChain documentSecurity(HttpSecurity http, JWTService jwt, JdbcTemplate jdbc,
            @Value("${cors.allowed-origin:}") List<String> origins) throws Exception {
        var cors = new CorsConfiguration();
        cors.setAllowedOriginPatterns(origins);
        cors.setAllowedMethods(List.of("GET", "POST", "HEAD", "OPTIONS"));
        cors.setAllowedHeaders(List.of("*"));
        // 별도 HTTPS 원점에서 재시도 대기와 다운로드 파일 이름을 읽을 수 있게 한다.
        cors.setExposedHeaders(List.of("Retry-After", "Content-Disposition"));
        cors.setAllowCredentials(true);
        var paths = new UrlBasedCorsConfigurationSource();
        paths.registerCorsConfiguration("/**", cors);

        // 토큰 검증을 끝낸 요청만 컨트롤러에서 owner ID를 받는다.
        return http.cors(config -> config.configurationSource(paths))
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(config -> config.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(config -> config.authenticationEntryPoint(
                        (request, response, failure) -> response.setStatus(HttpServletResponse.SC_UNAUTHORIZED)))
                .authorizeHttpRequests(request -> request
                        .requestMatchers(DocumentTranslationController.BASE, DocumentTranslationController.BASE + "/**")
                        .authenticated()
                        .anyRequest().denyAll())
                .addFilterBefore(new DocumentAccessFilter(jwt, jdbc), UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    /** 원본 문서 API가 필요로 하는 인증 주체의 계정 ID만 보유한다. */
    public record DocumentPrincipal(Long id) {
        /** 기존 MVC 인증 주체와 같은 계정 ID 프로퍼티를 제공한다. */
        public Long getId() {
            return id;
        }
    }

    private static final class DocumentAccessFilter extends OncePerRequestFilter {
        private final JWTService jwt;
        private final JdbcTemplate jdbc;

        // 일반 사용자 ORM을 시작하지 않고 access 검증과 JDBC 계정 조회를 사용한다.
        private DocumentAccessFilter(JWTService jwt, JdbcTemplate jdbc) {
            this.jwt = jwt;
            this.jdbc = jdbc;
        }

        /** 문서 본문을 읽기 전에 live 계정, 이메일, 현재 세션을 확인한다. */
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String header = request.getHeader("Authorization");
            if (header != null && header.startsWith("Bearer ")) {
                try {
                    var identity = jwt.verifySignedAccessIdentity(header.substring(7));
                    if (isCurrentAccount(identity)) {
                        var principal = new DocumentPrincipal(identity.id());
                        SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
                    }
                } catch (JwtException | IllegalArgumentException invalidCredentials) {
                    SecurityContextHolder.clearContext();
                } catch (DataAccessException unavailable) {
                    response.setHeader("Cache-Control", "no-store");
                    response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                    return;
                }
            }
            chain.doFilter(request, response);
        }

        // 비밀번호가 재설정된 구형 토큰과 폐기·만료되거나 다른 사용자의 세션을 거부한다.
        private boolean isCurrentAccount(JWTService.VerifiedAccessIdentity identity) {
            return jdbc.query("""
                    SELECT account.email FROM `user` account
                    WHERE account.id=? AND account.account_state='ACTIVE'
                      AND ((? IS NULL AND account.password_reset_at IS NULL) OR EXISTS (
                          SELECT 1 FROM auth_session active_session
                          WHERE active_session.id=? AND active_session.user_id=account.id
                            AND active_session.revoked_at IS NULL AND active_session.expires_at>UTC_TIMESTAMP(6)
                      ))
                    """, (row, index) -> row.getString(1), identity.id(), identity.sessionId(), identity.sessionId())
                    .stream().anyMatch(identity.email()::equals);
        }
    }
}
