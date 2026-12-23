package jp.co.translacat.domain.user.auth.mobile;

import jp.co.translacat.domain.user.auth.AuthAttemptLimiter;
import jp.co.translacat.domain.user.auth.AuthException;
import jp.co.translacat.domain.user.auth.session.AuthSessionService;
import jp.co.translacat.domain.user.dto.UserLoginResponseDto;
import jp.co.translacat.domain.user.repository.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.LockModeType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

@Service
public class MobileAuthService {
    private static final long REQUEST_TTL_SECONDS = 300;
    private static final long CODE_TTL_SECONDS = 60;
    private final MobileAuthRequestRepository requests;
    private final MobileAuthRedirects redirects;
    private final AuthSessionService sessions;
    private final UserRepository users;
    private final AuthAttemptLimiter attempts;
    private final Clock clock;

    @PersistenceContext private EntityManager entities;

    @Autowired
    public MobileAuthService(MobileAuthRequestRepository requests, MobileAuthRedirects redirects,
            AuthSessionService sessions, UserRepository users, AuthAttemptLimiter attempts) {
        this(requests, redirects, sessions, users, attempts, Clock.systemUTC());
    }

    MobileAuthService(MobileAuthRequestRepository requests, MobileAuthRedirects redirects, AuthSessionService sessions,
            UserRepository users, AuthAttemptLimiter attempts, Clock clock) {
        this.requests = requests;
        this.redirects = redirects;
        this.sessions = sessions;
        this.users = users;
        this.attempts = attempts;
        this.clock = clock;
    }

    /**
     * 앱의 PKCE 챌린지와 콜백 주소를 등록하고 짧은 수명의 로그인 요청을 반환한다.
     * @param codeChallenge 앱에서 보관한 verifier의 공개 챌린지
     * @param state 앱이 콜백에서 대조할 값
     * @param redirectUri 허용 목록으로 검사할 앱 콜백 주소
     * @param peer 서블릿이 제공한 연결 주소
     * @return 브라우저 로그인에 필요한 요청 ID와 유효 시간
     * @throws AuthException 요청 입력·콜백이 잘못됐거나 실행 한도가 초과된 경우
     */
    @Transactional
    public RequestResponse create(String codeChallenge, String state, String redirectUri, String peer) {
        // 공개 입력을 제한하고 허용된 앱 경로만 저장한다. verifier나 Google 토큰은 받지 않는다.
        requireMatch(codeChallenge, "[A-Za-z0-9_-]{43}");
        requireMatch(state, "[A-Za-z0-9_-]{43,128}");
        redirects.requireAllowed(redirectUri);
        acquire("MOBILE_CREATE_PEER", peerIdentity(peer));

        // 입력 검증과 연결 주소별 예약을 마친 뒤 아직 승인되지 않은 요청을 저장한다.
        Instant now = clock.instant();
        String requestId = UUID.randomUUID().toString();
        requests.saveAndFlush(MobileAuthRequest.create(
                requestId, codeChallenge, state, redirectUri, now, now.plusSeconds(REQUEST_TTL_SECONDS)));
        return new RequestResponse(requestId, REQUEST_TTL_SECONDS);
    }

    /**
     * 인증 사용자의 웹 승인으로 로그인 요청을 잠그고 한 번 교환할 수 있는 코드를 발급한다.
     * @param requestId 앱에서 만든 로그인 요청 ID
     * @param userId HTTP 경계가 서명과 인증 주체를 확인한 사용자 ID
     * @return 앱 콜백 URI, 교환 코드 원문과 상태값
     * @throws AuthException 현재 사용자나 요청이 유효하지 않거나 이미 승인·소비된 경우
     */
    @Transactional
    public AuthorizeResponse authorize(String requestId, Long userId) {
        // HTTP 경계는 BFF 서명을 확인하며 승인 주체는 검증된 Bearer principal만 사용한다.
        // 같은 요청의 다른 승인·교환과 행 잠금을 공유한다.
        String id = requireRequestId(requestId);
        if (userId == null || userId <= 0)
            throw invalidProof();

        // 시도 한도를 먼저 예약한 뒤 잠긴 요청의 만료와 현재 상태를 다시 확인한다.
        acquire("MOBILE_APPROVE_USER", String.valueOf(userId));
        MobileAuthRequest request = lock(id);
        Instant now = clock.instant();
        requireNotExpired(request, now);
        redirects.requireAllowed(request.getRedirectUri());
        if (request.getConsumedAt() != null)
            throw alreadyUsed();
        if (request.getApprovedAt() != null) {
            throw new AuthException(
                    HttpStatus.CONFLICT, "MOBILE_AUTH_ALREADY_APPROVED", "이미 승인한 로그인 요청입니다.");
        }
        if (!users.findById(userId).map(user -> user.isActiveAccount()).orElse(false))
            throw invalidProof();

        // 원문 코드는 이 응답 한 번에만 반환한다. 요청 전체 300초와 코드 최대 60초를 함께 지킨다.
        String code = MobileAuthProofs.issueCode();
        Instant codeExpiry = now.plusSeconds(CODE_TTL_SECONDS);
        if (codeExpiry.isAfter(request.getExpiresAt()))
            codeExpiry = request.getExpiresAt();
        request.approve(userId, MobileAuthProofs.hash(code), now, codeExpiry);
        return new AuthorizeResponse(request.getRedirectUri(), code, request.getState());
    }

    /**
     * 일회용 코드와 앱의 verifier를 확인한 뒤 승인 요청을 소비하고 로그인 세션을 만든다.
     * @param requestId 브라우저에서 승인한 모바일 로그인 요청 ID
     * @param code 승인 응답으로 전달된 교환 코드 원문
     * @param codeVerifier 앱에서 보관한 PKCE verifier
     * @param peer 서블릿에서 확인한 연결 주소
     * @return 기존 로그인 계약의 새 접근·갱신 토큰과 사용자 공개 정보
     * @throws AuthException 입력·승인 증명이 유효하지 않거나 요청이 만료·소비된 경우
     */
    @Transactional
    public UserLoginResponseDto exchange(String requestId, String code, String codeVerifier, String peer) {
        // RFC 7636 unreserved verifier만 허용하고 요청별·연결 주소별 잘못된 증명 시도를 제한한다.
        String id = requireRequestId(requestId);
        requireMatch(code, "[A-Za-z0-9_-]{43}");
        requireMatch(codeVerifier, "[A-Za-z0-9._~-]{43,128}");
        acquire("MOBILE_EXCHANGE_PEER", peerIdentity(peer));
        acquire("MOBILE_EXCHANGE_REQUEST", id);

        // 탈퇴가 user→승인 요청 순서로 정리하므로 교환도 같은 순서로 잠근다.
        // 아래 잠금 안에서 승인 소유자를 재검사하므로 이 예비 조회를 권한 증명으로 사용하지 않는다.
        MobileAuthRequest preliminary = requests.findById(id).orElseThrow(this::invalidProof);
        if (preliminary.getApprovedUserId() == null)
            throw invalidProof();

        var user = users.findLockedById(preliminary.getApprovedUserId()).orElseThrow(this::invalidProof);
        entities.refresh(user, LockModeType.PESSIMISTIC_WRITE);
        if (!user.isActiveAccount())
            throw invalidProof();

        // 사용자가 잠긴 상태에서 요청 행을 다시 읽어 탈퇴·복구·다른 교환 이후 상태를 포함해 검사한다.
        MobileAuthRequest request = lock(id);
        entities.refresh(request, LockModeType.PESSIMISTIC_WRITE);
        Instant now = clock.instant();
        requireNotExpired(request, now);
        redirects.requireAllowed(request.getRedirectUri());
        if (request.getConsumedAt() != null)
            throw alreadyUsed();
        if (request.getApprovedUserId() == null || request.getCodeExpiresAt() == null)
            throw invalidProof();
        // 비밀번호 재설정 전에 시작된 승인 교환으로 기존 로그인을 되살리지 않는다.
        if (user.getPasswordResetAt() != null && !request.getCreatedAt().isAfter(user.getPasswordResetAt())) {
            throw invalidProof();
        }
        if (!request.getCodeExpiresAt().isAfter(now))
            throw expired();

        // 계정 상태와 코드 만료가 유효할 때 코드 지문과 앱이 제시한 verifier를 함께 대조한다.
        boolean codeMatches = MobileAuthProofs.same(request.getCodeHash(), MobileAuthProofs.hash(code));
        boolean pkceMatches =
                MobileAuthProofs.same(request.getCodeChallenge(), MobileAuthProofs.challenge(codeVerifier));
        if (!codeMatches || !pkceMatches)
            throw invalidProof();

        // 일회용 소비와 독립 sid 생성은 같은 트랜잭션이다. 발급 실패 시 요청 소비도 되돌린다.
        if (!user.getId().equals(request.getApprovedUserId()))
            throw invalidProof();

        request.consume(now);
        return sessions.create(user);
    }

    @Scheduled(fixedDelayString = "${auth.mobile.cleanup-delay-ms:60000}",
            initialDelayString = "${auth.mobile.cleanup-initial-delay-ms:60000}")
    @Transactional
    public void cleanupExpired() {
        // 한 번에 최대 500개만 정리해 긴 삭제 트랜잭션과 원문 로그를 만들지 않는다.
        var expired = requests.findExpiredIds(clock.instant(), PageRequest.of(0, 500));
        if (!expired.isEmpty())
            requests.deleteAllByIdInBatch(expired);
    }

    private MobileAuthRequest lock(String id) {
        return requests.lockById(id).orElseThrow(
                ()
                        -> new AuthException(HttpStatus.BAD_REQUEST, "MOBILE_AUTH_INVALID_REQUEST",
                                "로그인 요청을 다시 시작해 주세요."));
    }

    private void requireNotExpired(MobileAuthRequest request, Instant now) {
        if (!request.getExpiresAt().isAfter(now))
            throw expired();
    }

    private String requireRequestId(String value) {
        requireMatch(value, "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
        return UUID.fromString(value).toString();
    }

    private void requireMatch(String value, String pattern) {
        if (value == null || value.length() > 128 || !value.matches(pattern)) {
            throw new AuthException(
                    HttpStatus.BAD_REQUEST, "MOBILE_AUTH_INVALID_INPUT", "앱 로그인 입력값을 확인해 주세요.");
        }
    }

    private String peerIdentity(String peer) {
        // 전달 헤더를 임의 신뢰하지 않는다. servlet이 제공한 연결 주소만 제한 키의 hash로 사용한다.
        return MobileAuthProofs.hash(peer == null || peer.isBlank() || peer.length() > 128 ? "unknown-peer" : peer);
    }

    private void acquire(String purpose, String identity) {
        try {
            attempts.acquire(purpose, identity);
        } catch (AuthException failure) {
            if (failure.getStatus() != HttpStatus.TOO_MANY_REQUESTS)
                throw failure;
            throw new AuthException(HttpStatus.TOO_MANY_REQUESTS, "MOBILE_AUTH_RATE_LIMITED",
                    "앱 로그인 요청이 많습니다. 잠시 후 다시 시도해 주세요.", failure.getRetryAfterSeconds());
        }
    }

    private AuthException invalidProof() {
        return new AuthException(HttpStatus.UNAUTHORIZED, "MOBILE_AUTH_INVALID_PROOF",
                "앱 로그인 확인에 실패했습니다. 다시 시작해 주세요.");
    }

    private AuthException expired() {
        return new AuthException(
                HttpStatus.GONE, "MOBILE_AUTH_EXPIRED", "앱 로그인 요청이 만료되었습니다. 다시 시작해 주세요.");
    }

    private AuthException alreadyUsed() {
        return new AuthException(HttpStatus.CONFLICT, "MOBILE_AUTH_ALREADY_USED", "이미 완료한 앱 로그인 요청입니다.");
    }

    public record RequestResponse(String requestId, long expiresIn) {}

    public record AuthorizeResponse(String redirectUri, String code, String state) {}
}
