package jp.co.translacat.domain.user.auth.session;

import jp.co.translacat.domain.user.auth.AuthException;
import jp.co.translacat.domain.user.dto.UserLoginResponseDto;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.repository.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.LockModeType;
import jp.co.translacat.global.security.JWTService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class AuthSessionService {
    private final AuthSessionRepository sessions;
    private final UserRepository users;
    private final JWTService jwt;

    @PersistenceContext private EntityManager entities;

    /**
     * 외부 인증 등 이미 신원이 확인된 사용자에게 독립된 로그인 세션을 발급한다.
     * @param user 앞선 인증에서 얻은 사용자
     * @return 새 세션에 연결된 접근·갱신 토큰과 사용자 공개 정보
     * @throws AuthException 최신 계정이 사용 불가 상태인 경우
     */
    @Transactional
    public UserLoginResponseDto create(User user) {
        return createLocked(user, null);
    }

    /**
     * 비밀번호 검증에 사용한 해시가 잠금 이후에도 현재 계정과 일치할 때 로그인 세션을 발급한다.
     * @param user 비밀번호가 검증된 사용자
     * @param authenticatedHash 검증에 사용한 저장 해시
     * @return 새 세션과 토큰이 담긴 로그인 응답
     * @throws AuthException 해시가 비었거나 잠금 뒤의 계정·해시 상태로는 발급할 수 없는 경우
     */
    @Transactional
    public UserLoginResponseDto createAfterPasswordAuthentication(User user, String authenticatedHash) {
        if (authenticatedHash == null || authenticatedHash.isBlank())
            throw invalidRefresh();
        return createLocked(user, authenticatedHash);
    }

    // 호출자의 트랜잭션에서 최신 계정과 선택적인 인증 해시를 확인한 뒤 갱신 토큰 해시를 저장하고 로그인 응답을 반환한다.
    private UserLoginResponseDto createLocked(User user, String authenticatedHash) {
        // 탈퇴와 새 발급이 같은 사용자 행을 잠가, 상태 변경 이후 세션이 되살아나지 않는다.
        User current = users.findLockedById(user.getId()).orElseThrow(this::invalidRefresh);
        entities.refresh(current, LockModeType.PESSIMISTIC_WRITE);
        if (!current.isActiveAccount())
            throw invalidRefresh();

        // 계정의 현재 상태를 확보한 뒤에 이전 비밀번호 검사 결과를 대조한다.
        // 비밀번호 확인 뒤 재설정이 먼저 완료되었으면 이전 확인 결과로 세션을 다시 만들지 않는다.
        if (authenticatedHash != null && !java.util.Objects.equals(authenticatedHash, current.getPassword())) {
            throw invalidRefresh();
        }

        user = current;

        // 계정과 해시가 유효할 때만 새 세션 ID와 토큰을 발급한다.
        // 로그인마다 독립된 식별자를 발급한다. 다른 브라우저·기기의 세션 행은 변경하지 않는다.
        String sessionId = UUID.randomUUID().toString();
        String refresh = jwt.generateRefreshToken(user.getId(), user.getEmail(), sessionId);
        Instant now = Instant.now();
        sessions.saveAndFlush(AuthSession.create(
                sessionId, user.getId(), hash(refresh), now, jwt.extractExpiration(refresh).toInstant()));

        // 기존 웹과 모바일이 같은 JSON 계약을 사용하고 refresh 원문은 응답에만 반환한다.
        return response(user, jwt.generateAccessToken(user.getId(), user.getEmail(), sessionId), refresh);
    }

    /**
     * 활성 세션과 일치하는 갱신 토큰으로 같은 세션의 새 접근 토큰을 발급한다.
     * @param refreshToken 요청자가 제시한 갱신 토큰 원문
     * @param userId 서명 검증으로 확인한 사용자 ID
     * @param sessionId 서명 검증으로 확인한 세션 ID
     * @return 새 접근 토큰과 재사용할 기존 갱신 토큰
     * @throws AuthException 토큰, 세션 또는 계정이 유효하지 않은 경우
     */
    @Transactional
    public UserLoginResponseDto refresh(String refreshToken, Long userId, String sessionId) {
        // 갱신과 logout은 같은 행을 잠가 폐기 상태를 덮어쓰거나 되살리지 않는다.
        AuthSession session = sessions.lockByIdAndUserId(sessionId, userId).orElseThrow(this::invalidRefresh);
        if (!session.activeAt(Instant.now()) || !sameHash(session.getRefreshTokenHash(), hash(refreshToken))) {
            throw invalidRefresh();
        }

        // 세션·토큰이 일치한 뒤에도 계정이 비활성 상태면 접근 토큰 발급을 중단한다.
        User user = users.findById(userId).orElseThrow(this::invalidRefresh);
        if (!user.isActiveAccount())
            throw invalidRefresh();

        // NextAuth의 동시 갱신과 호환되도록 기존 refresh 재사용 계약을 유지한다.
        // 새 access도 같은 sid를 가지므로 이후 logout이 완료되면 보호 경계에서 거부된다.
        return response(user, jwt.generateAccessToken(userId, user.getEmail(), sessionId), refreshToken);
    }

    @Transactional
    public void revoke(Long userId, String sessionId) {
        // 서명 검증으로 얻은 현재 사용자와 sid가 모두 일치하는 행만 폐기한다.
        sessions.lockByIdAndUserId(sessionId, userId).ifPresent(session -> session.revoke(Instant.now()));
    }

    // 접근 토큰의 실제 만료까지 남은 시간을 초 단위로 계산해 토큰과 공개 사용자 정보를 응답으로 구성한다.
    private UserLoginResponseDto response(User user, String accessToken, String refreshToken) {
        long expiresIn =
                Math.max(0, (jwt.extractExpiration(accessToken).getTime() - System.currentTimeMillis()) / 1000);
        return UserLoginResponseDto.builder()
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .accessTokenExpiresIn(expiresIn)
                .role(user.getAuthority())
                .publicId(user.getPublicId())
                .build();
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required");
        }
    }

    private boolean sameHash(String expected, String actual) {
        return expected != null
                && MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.US_ASCII), actual.getBytes(StandardCharsets.US_ASCII));
    }

    private AuthException invalidRefresh() {
        return new AuthException(HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN", "다시 로그인해 주세요.");
    }
}
