package jp.co.translacat.domain.user.auth.account;

import jakarta.persistence.EntityManager;
import jp.co.translacat.domain.user.auth.AuthException;
import jp.co.translacat.domain.user.auth.AuthAttemptLimiter;
import jp.co.translacat.domain.user.auth.email.EmailVerificationPurpose;
import jp.co.translacat.domain.user.auth.email.EmailVerificationService;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.enums.SocialType;
import jp.co.translacat.domain.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AccountAuthServiceTest {
    private static final Instant NOW = Instant.parse("2026-10-11T00:00:00Z");
    private final UserRepository users = mock(UserRepository.class);
    private final GoogleAuthIntentRepository intents = mock(GoogleAuthIntentRepository.class);
    private final ReauthenticationGrantRepository grants = mock(ReauthenticationGrantRepository.class);
    private final GoogleIdentityVerifier google = mock(GoogleIdentityVerifier.class);
    private final EmailVerificationService email = mock(EmailVerificationService.class);
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(4);
    private final AccountAuthService service = new AccountAuthService(users, intents, grants, google, email, passwords,
            mock(PlatformTransactionManager.class), mock(AuthAttemptLimiter.class), Clock.fixed(NOW, ZoneOffset.UTC));

    // 모의 EntityManager를 넣어 서비스가 잠금 뒤 다시 조회하는 호출을 실제 DB 없이 수행할 수 있게 한다.
    @BeforeEach
    void preparePersistenceBoundary() {
        // 준비: 실제 DB 재조회/잠금 동작은 별도 통합 테스트에서 검증한다.
        ReflectionTestUtils.setField(service, "entityManager", mock(EntityManager.class));
    }

    // 현재 비밀번호가 다르면 Google 연결 토큰을 저장하거나 공급자를 호출하기 전에 거부하는지 검증한다.
    @Test
    void linkStartRequiresExistingPasswordBeforeIssuingIntent() {
        // 준비
        User user = localUser();
        when(users.findLockedById(1L)).thenReturn(Optional.of(user));

        // 실행 및 검증
        assertError(
                () -> service.startGoogle(1L, GoogleAuthPurpose.LINK, "wrong-password"), "CURRENT_PASSWORD_INVALID");
        verifyNoInteractions(intents, google);
    }

    // 연결 시작 응답의 두 원문에 해당하는 해시와 현재 사용자·목적·만료가 저장되는지 검증한다.
    @Test
    void startStoresHashesAndBindsIntentToUserAndPurpose() {
        // 준비
        when(users.findLockedById(1L)).thenReturn(Optional.of(localUser()));

        // 실행
        var result = service.startGoogle(1L, GoogleAuthPurpose.LINK, "existing-password");

        // 발급 응답에서 받은 두 원문을 저장 인수와 대조해 해시와 소유 범위를 확인한다.
        var captor = ArgumentCaptor.forClass(GoogleAuthIntent.class);
        verify(intents).save(captor.capture());
        var saved = captor.getValue();
        assertThat(saved.getTokenHash())
                .isEqualTo(AccountProofTokens.hash(result.intentToken()))
                .isNotEqualTo(result.intentToken());
        assertThat(saved.getNonceHash())
                .isEqualTo(AccountProofTokens.hash(result.nonce()))
                .isNotEqualTo(result.nonce());
        assertThat(saved.getPurpose()).isEqualTo(GoogleAuthPurpose.LINK);
        assertThat(saved.getUserId()).isEqualTo(1L);
        assertThat(saved.getExpiresAt()).isEqualTo(NOW.plusSeconds(300));
    }

    // 한 차례 연결로 기존 계정 식별자와 비밀번호를 보존하고 소비한 intent의 재사용을 차단하는지 검증한다.
    @Test
    void googleLinkKeepsOriginalAccountAndCannotReplayIntent() {
        // 준비
        User user = localUser();
        String originalPassword = user.getPassword();
        GoogleAuthIntent intent = prepareIntent(user, GoogleAuthPurpose.LINK, NOW.plusSeconds(300));
        when(google.verify("signed-token")).thenReturn(identity("google-sub", "user@example.com", "nonce"));

        // 실행
        var result = service.completeGoogle(1L, "intent", "signed-token");

        // 검증: 로그인 수단만 추가하고 기존 식별자와 비밀번호는 그대로 유지한다.
        assertThat(result).containsEntry("linked", true);
        assertThat(user.getId()).isEqualTo(1L);
        assertThat(user.getPublicId()).isEqualTo("TCAT-USER0001");
        assertThat(user.getPassword()).isEqualTo(originalPassword);
        assertThat(user.isGoogleLinked()).isTrue();
        assertThat(intent.getConsumedAt()).isEqualTo(NOW);

        // 첫 호출의 소비 기록을 확인한 뒤 다시 보내 두 번째 요청은 공급자를 호출하기 전에 거부되는지 본다.
        assertError(() -> service.completeGoogle(1L, "intent", "signed-token"), "AUTH_PROOF_INVALID_OR_EXPIRED");
        verify(google, times(1)).verify(any());
    }

    // 다른 인증 사용자가 제출한 intent를 외부 검증·계정 저장보다 먼저 거부하는지 검증한다.
    @Test
    void intentCannotBeUsedByDifferentLoggedInUser() {
        // 준비
        prepareIntent(localUser(), GoogleAuthPurpose.LINK, NOW.plusSeconds(300));

        // 실행 및 검증
        assertError(() -> service.completeGoogle(2L, "intent", "signed-token"), "AUTH_PROOF_INVALID_OR_EXPIRED");
        verifyNoInteractions(google);
        verify(users, never()).saveAndFlush(any());
    }

    // 만료와 현재 시각이 같은 intent를 공급자 호출 전에 중단하는지 검증한다.
    @Test
    void expiryBoundaryIsRejectedBeforeGoogleVerification() {
        // 준비
        prepareIntent(localUser(), GoogleAuthPurpose.LINK, NOW);

        // 실행 및 검증
        assertError(() -> service.completeGoogle(1L, "intent", "signed-token"), "AUTH_PROOF_INVALID_OR_EXPIRED");
        verifyNoInteractions(google);
    }

    // 검증된 이메일이 같아도 nonce가 다르면 계정을 연결하거나 intent를 소비하지 않는지 검증한다.
    @Test
    void nonceMismatchCannotLinkEvenWithSameVerifiedEmail() {
        // 준비
        User user = localUser();
        GoogleAuthIntent intent = prepareIntent(user, GoogleAuthPurpose.LINK, NOW.plusSeconds(300));
        when(google.verify("signed-token")).thenReturn(identity("google-sub", "user@example.com", "different-nonce"));

        // 실행 및 검증
        assertError(() -> service.completeGoogle(1L, "intent", "signed-token"), "GOOGLE_NONCE_MISMATCH");
        assertThat(user.isGoogleLinked()).isFalse();
        assertThat(intent.getConsumedAt()).isNull();
        verify(users, never()).saveAndFlush(any());
    }

    // 같은 nonce로 돌아온 다른 이메일의 Google 계정이 현재 로컬 계정에 연결되지 않는지 검증한다.
    @Test
    void googleEmailMismatchCannotLink() {
        // 준비
        prepareIntent(localUser(), GoogleAuthPurpose.LINK, NOW.plusSeconds(300));
        when(google.verify("signed-token")).thenReturn(identity("google-sub", "other@example.com", "nonce"));

        // 실행 및 검증
        assertError(() -> service.completeGoogle(1L, "intent", "signed-token"), "GOOGLE_EMAIL_MISMATCH");
        verify(users, never()).saveAndFlush(any());
    }

    // 다른 사용자에게 연결된 Google subject의 소유권을 보존하는지 검증한다.
    @Test
    void googleSubjectAlreadyOwnedByAnotherUserCannotMove() {
        // 준비
        prepareIntent(localUser(), GoogleAuthPurpose.LINK, NOW.plusSeconds(300));
        when(google.verify("signed-token")).thenReturn(identity("google-sub", "user@example.com", "nonce"));
        User other = googleUser();
        other.setId(2L);
        when(users.findBySocialIdAndSocialType("google-sub", SocialType.GOOGLE)).thenReturn(Optional.of(other));

        // 실행 및 검증
        assertError(() -> service.completeGoogle(1L, "intent", "signed-token"), "GOOGLE_ALREADY_LINKED");
        verify(users, never()).saveAndFlush(any());
    }

    // 동일 이메일의 별도 subject에 기존 연결의 재인증 증명이 발급되지 않는지 검증한다.
    @Test
    void reauthenticationRejectsDifferentSubjectEvenWhenEmailMatches() {
        // 준비
        prepareIntent(googleUser(), GoogleAuthPurpose.REAUTHENTICATE, NOW.plusSeconds(300));
        when(google.verify("signed-token")).thenReturn(identity("other-sub", "user@example.com", "nonce"));

        // 실행 및 검증
        assertError(() -> service.completeGoogle(1L, "intent", "signed-token"), "GOOGLE_ACCOUNT_MISMATCH");
        verifyNoInteractions(grants);
    }

    // Google 이메일이 변경된 뒤에도 기존 subject가 같으면 현재 사용자에게 비밀번호 추가 증명을 발급하는지 검증한다.
    @Test
    void reauthenticationAcceptsLinkedSubjectAfterProviderEmailChanges() {
        // 준비
        prepareIntent(googleUser(), GoogleAuthPurpose.REAUTHENTICATE, NOW.plusSeconds(300));
        when(google.verify("signed-token")).thenReturn(identity("google-sub", "changed@example.com", "nonce"));

        // 실행
        var result = service.completeGoogle(1L, "intent", "signed-token");

        // 검증: 기존 연결의 subject를 확인한 경우에만 비밀번호 추가용 증명을 만든다.
        var captor = ArgumentCaptor.forClass(ReauthenticationGrant.class);
        verify(grants).save(captor.capture());
        assertThat(captor.getValue().getTokenHash())
                .isEqualTo(AccountProofTokens.hash((String) result.get("reauthToken")));
        assertThat(captor.getValue().getPurpose()).isEqualTo("ADD_PASSWORD");
        assertThat(captor.getValue().getUserId()).isEqualTo(1L);
    }

    // 비밀번호 추가가 두 증명을 사용하고 해시와 이메일 확인 시각을 기록하면서 Google 연결을 유지하는지 검증한다.
    @Test
    void passwordAdditionConsumesBothProofsAndPreservesGoogleLink() {
        // 준비
        User user = googleUser();
        when(users.findLockedById(1L)).thenReturn(Optional.of(user));
        ReauthenticationGrant grant = prepareGrant(1L, NOW.plusSeconds(300));

        // 실행
        service.addPassword(1L, "new-password-2026", "email-proof", "reauth");

        // 증명 소비와 최종 계정 상태를 모두 확인해 인증 확인만 한 경우가 통과하지 않게 한다.
        verify(email).consume("email-proof", "user@example.com", EmailVerificationPurpose.ADD_PASSWORD, 1L);
        assertThat(passwords.matches("new-password-2026", user.getPassword())).isTrue();
        assertThat(user.isGoogleLinked()).isTrue();
        assertThat(user.getSocialId()).isEqualTo("google-sub");
        assertThat(grant.getConsumedAt()).isEqualTo(NOW);
        assertThat(user.getEmailVerifiedAt()).isEqualTo(NOW);
    }

    // 다른 사용자에게 발급된 재인증 증명이 거부돼 이메일 증명과 계정 상태가 남는지 검증한다.
    @Test
    void passwordAdditionRejectsAnotherUsersReauthenticationProof() {
        // 준비
        when(users.findLockedById(1L)).thenReturn(Optional.of(googleUser()));
        prepareGrant(2L, NOW.plusSeconds(300));

        // 실행 및 검증
        assertError(()
                            -> service.addPassword(1L, "new-password-2026", "email-proof", "reauth"),
                "AUTH_PROOF_INVALID_OR_EXPIRED");
        verifyNoInteractions(email);
        verify(users, never()).saveAndFlush(any());
    }

    // 만료 경계에 도달한 증명과 만료 전이라도 이미 사용한 증명에 같은 거절 계약이 적용되는지 검증한다.
    @Test
    void passwordAdditionRejectsExpiredAndConsumedProofs() {
        // 준비
        when(users.findLockedById(1L)).thenReturn(Optional.of(googleUser()));
        prepareGrant(1L, NOW);

        // 실행 및 검증: 만료시각과 같은 시점부터 거절한다.
        assertError(()
                            -> service.addPassword(1L, "new-password-2026", "email-proof", "reauth"),
                "AUTH_PROOF_INVALID_OR_EXPIRED");

        // 준비 및 검증: 유효기간 안이어도 이미 사용한 증명은 거절한다.
        ReauthenticationGrant consumed = prepareGrant(1L, NOW.plusSeconds(300));
        consumed.consume(NOW.minusSeconds(1));
        assertError(()
                            -> service.addPassword(1L, "new-password-2026", "email-proof", "reauth"),
                "AUTH_PROOF_INVALID_OR_EXPIRED");
        verifyNoInteractions(email);
    }

    // 같은 사용자의 유효한 토큰도 작업 목적이 다르면 이메일 증명과 계정 갱신에 도달하지 않는지 검증한다.
    @Test
    void passwordAdditionRejectsProofForDifferentPurpose() {
        // 준비: 다른 작업용 증명이 같은 사용자에게 발급된 경우를 재현한다.
        when(users.findLockedById(1L)).thenReturn(Optional.of(googleUser()));
        ReauthenticationGrant grant = prepareGrant(1L, NOW.plusSeconds(300));
        ReflectionTestUtils.setField(grant, "purpose", "OTHER_ACTION");

        // 실행 및 검증
        assertError(()
                            -> service.addPassword(1L, "new-password-2026", "email-proof", "reauth"),
                "AUTH_PROOF_INVALID_OR_EXPIRED");
        verifyNoInteractions(email);
        verify(users, never()).saveAndFlush(any());
    }

    // 이미 비밀번호가 있는 Google 계정의 추가 요청이 저장 해시와 두 증명의 사용 상태를 바꾸지 않는지 검증한다.
    @Test
    void passwordAdditionNeverOverwritesExistingPassword() {
        // 준비
        User user = googleUser();
        user.setPassword("existing-encoded-password");
        when(users.findLockedById(1L)).thenReturn(Optional.of(user));

        // 실행 및 검증
        assertError(
                () -> service.addPassword(1L, "new-password-2026", "email-proof", "reauth"), "PASSWORD_ALREADY_SET");
        assertThat(user.getPassword()).isEqualTo("existing-encoded-password");
        verifyNoInteractions(email, grants);
    }

    // 지정한 목적·시각의 사용자 1용 intent를 만든다. 사전 조회는 호출 시점의 소비 상태를 반영한다.
    private GoogleAuthIntent prepareIntent(User user, GoogleAuthPurpose purpose, Instant expiry) {
        GoogleAuthIntent intent = GoogleAuthIntent.create("intent", 1L, purpose, "nonce", expiry);
        String hash = AccountProofTokens.hash("intent");

        // 소비가 끝난 뒤 조회하면 최신 값을 돌려주도록 스냅샷을 각 모의 호출에서 다시 만든다.
        when(intents.findStateByHash(hash))
                .thenAnswer(call -> Optional.of(new GoogleAuthIntentSnapshot(
                        intent.getUserId(), intent.getExpiresAt(), intent.getConsumedAt())));
        when(intents.findLockedByHash(hash)).thenReturn(Optional.of(intent));
        when(users.findLockedById(1L)).thenReturn(Optional.of(user));
        return intent;
    }

    // 지정한 사용자·만료를 가진 재인증 증명을 만들고 모의 해시 잠금 조회에 연결한다.
    private ReauthenticationGrant prepareGrant(Long userId, Instant expiry) {
        ReauthenticationGrant grant = ReauthenticationGrant.create("reauth", userId, expiry);
        when(grants.findLockedByHash(AccountProofTokens.hash("reauth"))).thenReturn(Optional.of(grant));
        return grant;
    }

    private GoogleIdentityVerifier.Identity identity(String subject, String email, String nonce) {
        return new GoogleIdentityVerifier.Identity(subject, email, "Google name", nonce);
    }

    // 실제 해시 비교에 쓸 로컬 비밀번호를 가진 사용자 1을 만들어 반환한다.
    private User localUser() {
        User user = User.createLocalUser(
                "user@example.com", passwords.encode("existing-password"), "Nickname", Role.USER, "TCAT-USER0001");
        user.setId(1L);
        return user;
    }

    // 동일한 내부 ID를 사용하고 Google 로그인만 가능한 사용자 테스트 값을 반환한다.
    private User googleUser() {
        User user = User.createSocialUser(
                "user@example.com", "Nickname", SocialType.GOOGLE, "google-sub", Role.USER, "TCAT-USER0001");
        user.setId(1L);
        return user;
    }

    private void assertError(org.assertj.core.api.ThrowableAssert.ThrowingCallable action, String code) {
        assertThatThrownBy(action).isInstanceOfSatisfying(
                AuthException.class, failure -> assertThat(failure.getErrorCode()).isEqualTo(code));
    }
}
