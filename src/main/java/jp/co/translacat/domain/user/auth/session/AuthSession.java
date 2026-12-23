package jp.co.translacat.domain.user.auth.session;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "auth_session",
        indexes =
        {
            @Index(name = "ix_auth_session_user", columnList = "user_id")
            , @Index(name = "ix_auth_session_expiry", columnList = "expires_at")
        })
public class AuthSession {
    @Id
    @Column(length = 36, nullable = false, updatable = false)
    private String id;

    @Column(name = "user_id", nullable = false, updatable = false) private Long userId;

    @Column(name = "refresh_token_hash", length = 64, nullable = false, updatable = false)
    private String refreshTokenHash;

    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    @Column(name = "expires_at", nullable = false, updatable = false) private Instant expiresAt;

    @Column(name = "revoked_at") private Instant revokedAt;

    /**
     * 지정한 세션 식별자와 갱신 토큰 지문으로 아직 폐기되지 않은 저장 엔티티를 만든다.
     * @param id 발급된 세션 식별자
     * @param userId 세션 소유자
     * @param refreshTokenHash 갱신 토큰의 저장용 해시
     * @param createdAt 세션 생성 시각
     * @param expiresAt 갱신 토큰이 만료되는 시각
     * @return 호출자가 저장할 새 세션
     */
    public static AuthSession create(
            String id, Long userId, String refreshTokenHash, Instant createdAt, Instant expiresAt) {
        AuthSession session = new AuthSession();
        session.id = id;
        session.userId = userId;
        session.refreshTokenHash = refreshTokenHash;
        session.createdAt = createdAt;
        session.expiresAt = expiresAt;
        return session;
    }

    public boolean activeAt(Instant now) {
        return revokedAt == null && expiresAt.isAfter(now);
    }

    public void revoke(Instant now) {
        if (revokedAt == null)
            revokedAt = now;
    }
}
