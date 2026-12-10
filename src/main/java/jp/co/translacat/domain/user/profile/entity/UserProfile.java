package jp.co.translacat.domain.user.profile.entity;

import jakarta.persistence.*;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.global.jpa.BaseAuditable;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * ユーザーの表示名、自己紹介、画像キーと論理削除状態を保持する JPA エンティティ。
 */
@Entity
@Getter
@Table(name = "user_profile",
        uniqueConstraints = { @UniqueConstraint(name = "uk_user_profile_user_id", columnNames = "user_id") })
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class UserProfile extends BaseAuditable {
    public static final int NICKNAME_MAX_LENGTH = 30;
    public static final int IMAGE_OBJECT_KEY_MAX_LENGTH = 500;
    public static final int BIO_MAX_LENGTH = 200;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false, updatable = false)
    private User user;

    @Column(nullable = false, length = NICKNAME_MAX_LENGTH)
    private String nickname;

    @Column(name = "profile_image_object_key", length = IMAGE_OBJECT_KEY_MAX_LENGTH)
    private String profileImageObjectKey;

    @Column(name = "profile_background_image_object_key", length = IMAGE_OBJECT_KEY_MAX_LENGTH)
    private String profileBackgroundImageObjectKey;

    @Column(length = BIO_MAX_LENGTH)
    private String bio;

    @Column(nullable = false)
    private boolean deleted = false;

    @Column(name = "deleted_at")
    private LocalDateTime deletedAt;

    // 所有者と表示テキストを持つプロファイルを作る。初期テキストにも更新時と同じ長さ制限を適用する。
    private UserProfile(User user, String nickname, String bio) {
        this.user = user;
        this.nickname = validateNickname(nickname);
        this.bio = validateBio(bio);
    }

    /**
     * ユーザー情報から初期ニックネームを選び、自己紹介が空のプロファイルを作る。画像キーは設定しない。
     */
    public static UserProfile createDefault(User user) {
        return new UserProfile(user, buildDefaultNickname(user), null);
    }

    /**
     * 表示名と自己紹介を受け取って正規化する。空の自己紹介は null として保存する。
     * @throws BusinessException ニックネームが空、またはどちらかの値が上限を超える場合
     */
    public void updateText(String nickname, String bio) {
        this.nickname = validateNickname(nickname);
        this.bio = validateBio(bio);
    }

    /**
     * プロフィール画像キーを検証して置き換え、呼び出し側の後処理に使う古いキーを返す。
     * @return 置き換える前のキー。画像が未設定なら null
     */
    public String replaceProfileImageObjectKey(String objectKey) {
        String oldObjectKey = this.profileImageObjectKey;
        this.profileImageObjectKey = validateObjectKey(objectKey);
        return oldObjectKey;
    }

    /**
     * 背景画像キーを検証して置き換え、古いキーを返す。既存の画像オブジェクトは呼び出し側が管理する。
     * @return 置き換える前のキー。背景画像が未設定なら null
     */
    public String replaceProfileBackgroundImageObjectKey(String objectKey) {
        String oldObjectKey = this.profileBackgroundImageObjectKey;
        this.profileBackgroundImageObjectKey = validateObjectKey(objectKey);
        return oldObjectKey;
    }

    /**
     * プロフィール画像の参照を外し、直前のキーを返す。未設定なら null を返す。
     */
    public String clearProfileImage() {
        String oldObjectKey = this.profileImageObjectKey;
        this.profileImageObjectKey = null;
        return oldObjectKey;
    }

    /**
     * 背景画像の参照を外し、直前のキーを返す。未設定なら null を返す。
     */
    public String clearProfileBackgroundImage() {
        String oldObjectKey = this.profileBackgroundImageObjectKey;
        this.profileBackgroundImageObjectKey = null;
        return oldObjectKey;
    }

    /**
     * 論理削除の印と呼び出した時刻を保存する。表示テキストと画像参照は保持する。
     */
    public void softDelete() {
        this.deleted = true;
        this.deletedAt = LocalDateTime.now();
    }

    // ユーザー名、メールアドレスのローカル部、公開 ID の順に初期表示名を選ぶ。
    private static String buildDefaultNickname(User user) {
        if (hasText(user.getUsername())) {
            return trimToMax(user.getUsername(), NICKNAME_MAX_LENGTH);
        }

        // ユーザー名がない場合に限り、メールアドレス全体ではなくローカル部を候補にする。
        if (hasText(user.getEmail())) {
            String emailPrefix = user.getEmail().split("@")[0];
            if (hasText(emailPrefix)) {
                return trimToMax(emailPrefix, NICKNAME_MAX_LENGTH);
            }
        }

        if (hasText(user.getPublicId())) {
            return trimToMax(user.getPublicId(), NICKNAME_MAX_LENGTH);
        }

        return "TranslaCat User";
    }

    // 表示名の必須条件を先に確認し、前後の空白を除いた値に文字数制限を適用する。
    private static String validateNickname(String nickname) {
        if (!hasText(nickname)) {
            throw new BusinessException("닉네임은 필수입니다.", "USER_PROFILE_NICKNAME_REQUIRED");
        }

        String trimmed = nickname.trim();

        if (trimmed.length() > NICKNAME_MAX_LENGTH) {
            throw new BusinessException(
                    "닉네임은 " + NICKNAME_MAX_LENGTH + "자 이하로 입력해주세요.", "USER_PROFILE_NICKNAME_TOO_LONG");
        }

        return trimmed;
    }

    // 画像キーの存在と保存可能な長さを検証し、前後の空白を除いたキーを返す。
    private static String validateObjectKey(String objectKey) {
        if (!hasText(objectKey)) {
            throw new BusinessException("이미지 object key는 필수입니다.", "PROFILE_IMAGE_OBJECT_KEY_REQUIRED");
        }

        String trimmed = objectKey.trim();

        if (trimmed.length() > IMAGE_OBJECT_KEY_MAX_LENGTH) {
            throw new BusinessException(
                    "이미지 object key 길이가 허용 범위를 초과했습니다.", "PROFILE_IMAGE_OBJECT_KEY_TOO_LONG");
        }

        return trimmed;
    }

    // 空欄を null に統一する。入力がある場合は空白を除いて自己紹介の保存上限を確認する。
    private static String validateBio(String bio) {
        if (!hasText(bio)) {
            return null;
        }

        String trimmed = bio.trim();

        if (trimmed.length() > BIO_MAX_LENGTH) {
            throw new BusinessException(
                    "자기소개는 " + BIO_MAX_LENGTH + "자 이하로 입력해주세요.", "USER_PROFILE_BIO_TOO_LONG");
        }

        return trimmed;
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    // 空白除去後の初期表示名が列幅を超えるときだけ、指定長まで切り詰める。
    private static String trimToMax(String value, int maxLength) {
        String trimmed = value.trim();

        if (trimmed.length() <= maxLength) {
            return trimmed;
        }

        return trimmed.substring(0, maxLength);
    }
}
