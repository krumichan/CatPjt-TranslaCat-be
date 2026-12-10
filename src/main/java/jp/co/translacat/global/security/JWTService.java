package jp.co.translacat.global.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import jp.co.translacat.domain.user.auth.session.AuthSessionRepository;
import jp.co.translacat.domain.user.repository.UserRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * JWTService 클래스
 * <p>
 * JWT(JSON Web Token) 생성, 검증, 파싱 관련 서비스 클래스입니다.
 */
@Service
public class JWTService {
    private final String KEY_ID = "id";

    private final long accessTokenExpiredAt;
    private final long refreshTokenExpiredAt;
    private final String secretKey;
    private final AuthSessionRepository sessions;
    private final UserRepository users;

    /**
     * JWTService 생성자
     * HmacSHA256 알고리즘으로 SecretKey를 생성하고 Base64로 인코딩
     */
    public JWTService(@Value("${jwt.token.secret-key}") String secretKey,
            @Value("${jwt.token.expired.access}") long accExpiredAt,
            @Value("${jwt.token.expired.refresh}") long rfExpiredAt) {
        this(secretKey, accExpiredAt, rfExpiredAt, (AuthSessionRepository) null);
    }

    @Autowired
    public JWTService(@Value("${jwt.token.secret-key}") String secretKey,
            @Value("${jwt.token.expired.access}") long accExpiredAt,
            @Value("${jwt.token.expired.refresh}") long rfExpiredAt, ObjectProvider<AuthSessionRepository> sessions,
            ObjectProvider<UserRepository> users) {
        this(secretKey, accExpiredAt, rfExpiredAt, sessions.getIfAvailable(), users.getIfAvailable());
    }

    public JWTService(String secretKey, long accExpiredAt, long rfExpiredAt, AuthSessionRepository sessions) {
        this(secretKey, accExpiredAt, rfExpiredAt, sessions, null);
    }

    public JWTService(String secretKey, long accExpiredAt, long rfExpiredAt, AuthSessionRepository sessions,
            UserRepository users) {
        accessTokenExpiredAt = accExpiredAt;
        refreshTokenExpiredAt = rfExpiredAt;

        this.secretKey = secretKey;
        this.sessions = sessions;
        this.users = users;
    }

    /**
     * Access Token 생성
     *
     * @param userId 사용자 ID
     * @param email  사용자 Email
     * @return JWT Access Token (5분 만료)
     */
    public String generateAccessToken(Long userId, String email) {
        return generateAccessToken(userId, email, null);
    }

    /** 사용자와 선택적 세션 ID를 액세스 용도로 서명한다. 세션 값이 없으면 이전 발급 형태를 사용한다. */
    public String generateAccessToken(Long userId, String email, String sessionId) {
        Map<String, Object> claims = new HashMap<>();
        claims.put(this.KEY_ID, userId);
        claims.put("token_use", "access");
        if (sessionId != null)
            claims.put("sid", sessionId);

        // 용도와 세션 claim이 확정된 뒤 액세스 설정의 수명으로 서명한다.
        return this.generateToken(email, claims, accessTokenExpiredAt);
    }

    /**
     * Refresh Token 생성
     *
     * @param userId 사용자 ID
     * @param email  사용자 Email
     * @return JWT Refresh Token (7일 만료)
     */
    public String generateRefreshToken(Long userId, String email) {
        return generateRefreshToken(userId, email, null);
    }

    /** 사용자와 선택적 세션 ID를 갱신 용도로 서명한다. 발급 수명은 갱신 토큰 설정을 따른다. */
    public String generateRefreshToken(Long userId, String email, String sessionId) {
        Map<String, Object> claims = new HashMap<>();
        claims.put(this.KEY_ID, userId);
        claims.put("token_use", "refresh");
        if (sessionId != null)
            claims.put("sid", sessionId);

        // 동일한 구조에 갱신 용도를 남긴 뒤 별도 만료 설정으로 서명한다.
        return this.generateToken(email, claims, refreshTokenExpiredAt);
    }

    /**
     * 주체와 부가 claim에 토큰별 ID·발급·만료 시간을 붙이고 설정된 키로 서명한다.
     *
     * @param subject   subject (JWT 주체)
     * @param claims    JWT payload
     * @param expiredAt 만료 시간(ms)
     * @return JWT 문자열
     */
    private String generateToken(String subject, Map<String, Object> claims, Long expiredAt) {
        return Jwts.builder()
                .claims()
                .add(claims)
                .subject(subject)
                .id(UUID.randomUUID().toString())
                .issuedAt(new Date(System.currentTimeMillis()))
                .expiration(new Date(System.currentTimeMillis() + expiredAt))
                .and()
                // 필요한 claim을 모두 설정한 뒤 서명하고 compact 문자열을 만든다.
                .signWith(getKey())
                .compact();
    }

    /**
     * SecretKey 가져오기
     * <p>
     * Base64 디코딩 후 HMAC SHA256 키 생성
     */
    private SecretKey getKey() {
        byte[] keyBytes = Decoders.BASE64.decode(secretKey);
        return Keys.hmacShaKeyFor(keyBytes);
    }

    /**
     * JWT에서 username(subject) 추출
     */
    public String extractUsername(String token) {
        return extractEmail(token);
    }

    public String extractEmail(String token) {
        return extractClaim(token, Claims::getSubject);
    }

    /**
     * JWT에서 특정 claim 추출
     *
     * @param token          JWT 문자열
     * @param claimsResolver Claims에서 특정 값 추출 함수
     * @param <T>            추출 타입
     * @return claim 값
     */
    private <T> T extractClaim(String token, Function<Claims, T> claimsResolver) {
        final Claims claims = extractAllClaims(token);
        return claimsResolver.apply(claims);
    }

    /**
     * JWT에서 모든 Claims 추출
     */
    private Claims extractAllClaims(String token) {
        return Jwts.parser().verifyWith(getKey()).build().parseSignedClaims(token).getPayload();
    }

    /**
     * JWT 검증
     *
     * @param token       JWT 문자열
     * @param userDetails UserDetails 객체
     * @return 유효하면 true
     */
    public boolean validateToken(String token, UserDetails userDetails) {
        // 보호 API에서는 access만 허용한다. 사용자 조회 결과와 토큰의 회원 ID도 일치해야 한다.
        Claims claims = extractAllClaims(token);
        if (!isAccessToken(claims) || !hasActiveSession(claims) || !activeAccount(claims) || !userDetails.isEnabled()
                || !userDetails.getUsername().equals(claims.getSubject())) {
            return false;
        }
        return !(userDetails instanceof UserPrincipal principal)
                || principal.getId().equals(claims.get(KEY_ID, Long.class));
    }

    /** 서명과 만료를 검사하고 액세스 용도·세션·계정 상태를 통과한 토큰의 사용자 ID를 읽는다. 거절 시 JwtException을 전달한다. */
    public Long getAccessId(String token) {
        Claims claims = extractAllClaims(token);

        // 파싱과 서명이 유효한 claim에서만 권한 범위와 현재 계정 상태를 조회한다.
        if (!isAccessToken(claims) || !hasActiveSession(claims) || !activeAccount(claims)) {
            throw new JwtException("Access token required");
        }
        return claims.get(KEY_ID, Long.class);
    }

    public String getSessionId(String token) {
        return sessionId(extractAllClaims(token));
    }

    // 선택적 세션 claim을 읽어 현행 UUID 형식을 확인한다. 없는 경우 null을 반환하고 형식 오류는 JwtException으로 거절한다.
    private String sessionId(Claims claims) {
        String id = claims.get("sid", String.class);
        if (id != null && !id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new JwtException("Invalid authentication session");
        }
        return id;
    }

    // 구형 sid 없는 토큰을 허용하고, 세션이 포함된 토큰은 해당 사용자의 미폐기·미만료 세션이 실제 저장됐는지 확인한다.
    private boolean hasActiveSession(Claims claims) {
        // 구형 sid 없는 access는 기존 짧은 수명과 용도 검증을 유지한다.
        String sessionId = sessionId(claims);
        if (sessionId == null)
            return true;

        // 새 토큰은 서명만으로 허용하지 않는다. 폐기·만료·다른 사용자 세션은 즉시 거부한다.
        Long userId = claims.get(KEY_ID, Long.class);
        return sessions != null && userId != null
                && sessions.existsByIdAndUserIdAndRevokedAtIsNullAndExpiresAtAfter(sessionId, userId, Instant.now());
    }

    // 계정 저장소를 사용할 때는 활성 상태를 확인한다. sid 없는 구형 토큰은 비밀번호 재설정 이력이 없는 계정에서만 허용한다.
    private boolean activeAccount(Claims claims) {
        // 운영 생성자는 계정 저장소를 주입한다. sid 없는 구형 access도 탈퇴 상태를 우회하지 않는다.
        Long id = claims.get(KEY_ID, Long.class);
        return users == null
                || id != null
                        && users.findById(id)
                                .map(user -> user.isActiveAccount()
                                        && (sessionId(claims) != null || user.getPasswordResetAt() == null))
                                .orElse(false);
    }

    /** 유효하게 서명된 갱신 용도 또는 기존 무용도 토큰에서 활성 사용자의 ID를 읽고, 용도나 상태 불일치는 JwtException으로 전달한다. */
    public Long getRefreshId(String token) {
        Claims claims = extractAllClaims(token);
        String purpose = claims.get("token_use", String.class);
        // 기존 refresh는 DB에 저장된 원문과의 일치 검증을 서비스에서 계속 수행한다.
        if ((purpose != null && !"refresh".equals(purpose)) || !activeAccount(claims)) {
            throw new JwtException("Refresh token required");
        }
        return claims.get(KEY_ID, Long.class);
    }

    // 발급된 용도 claim을 우선하며 구형 claim은 두 설정의 수명이 실제로 구분되는 경우에만 짧은 토큰으로 판정한다.
    private boolean isAccessToken(Claims claims) {
        String purpose = claims.get("token_use", String.class);
        if (purpose != null) {
            return "access".equals(purpose);
        }

        // 이전 발급기가 만든 짧은 access만 호환한다. 긴 refresh나 수명이 구분되지 않는 설정은 거부한다.
        Date issued = claims.getIssuedAt();
        Date expires = claims.getExpiration();
        if (issued == null || expires == null || refreshTokenExpiredAt <= accessTokenExpiredAt) {
            return false;
        }
        long lifetime = expires.getTime() - issued.getTime();
        return lifetime > 0 && lifetime <= accessTokenExpiredAt;
    }

    /**
     * JWT 만료 시간 추출
     */
    public Date extractExpiration(String token) {
        return extractClaim(token, Claims::getExpiration);
    }

    /**
     * JWT payload에서 사용자 ID 추출
     */
    public Long getId(String token) {
        return this.extractAllClaims(token).get(this.KEY_ID, Long.class);
    }
}
