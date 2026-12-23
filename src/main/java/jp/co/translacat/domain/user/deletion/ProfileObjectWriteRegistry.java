package jp.co.translacat.domain.user.deletion;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.UUID;

/** 외부 저장 요청은 원래 프로필 트랜잭션이 rollback되어도 기록을 잃지 않는다. */
@Component
public class ProfileObjectWriteRegistry {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate independent;

    public ProfileObjectWriteRegistry(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 프로필 객체 쓰기 의도를 독립 트랜잭션에 남긴 후 업로드를 수행하고 확인 또는 불확실 상태를 기록한다.
     * @param userId 객체의 소유자
     * @param objectKey 실제 업로드에 사용할 프로필 객체 키
     * @param upload 기록이 먼저 커밋된 뒤 1회 실행할 업로드
     * @throws RuntimeException 키 검증, 상태 기록 또는 업로드가 실패한 경우
     */
    public void write(long userId, String objectKey, Runnable upload) {
        if (!ownedProfileKey(userId, objectKey))
            throw DeletionTokens.invalid();

        String id = UUID.randomUUID().toString();
        // scalar user_id는 outer 트랜잭션이 보유한 사용자 행과 FK 잠금을 경합하지 않는다.
        independent.executeWithoutResult(
                status -> jdbc.update(
                        "insert into profile_object_write (id,user_id,object_key,state,started_at) values (?,?,?,'STARTED',?)",
                        id, userId, objectKey, java.sql.Timestamp.from(Instant.now())));

        // 쓰기 의도를 커밋한 뒤 외부 저장소를 호출한다. 정상 반환 시에만 완료 상태를 기록한다.
        try {
            upload.run();
            independent.executeWithoutResult(
                    status -> jdbc.update(
                            "update profile_object_write set state='ACKNOWLEDGED',finished_at=? where id=? and state='STARTED'",
                            java.sql.Timestamp.from(Instant.now()), id));
        } catch (RuntimeException failed) {
            // timeout/통신 오류는 제공자에서 실행하지 않았다는 증거가 아니다. 시각 경과만으로 이 상태를 완료하지 않는다.
            independent.executeWithoutResult(
                    status -> jdbc.update(
                            "update profile_object_write set state='UNCERTAIN' where id=? and state='STARTED'", id));
            throw failed;
        }
    }

    static boolean ownedProfileKey(long userId, String key) {
        return userId > 0 && key != null && key.length() <= 500
                && key.matches("user-profile/" + userId + "/(?:profile|background)/[A-Za-z0-9_-]+\\.[A-Za-z0-9]+");
    }
}
