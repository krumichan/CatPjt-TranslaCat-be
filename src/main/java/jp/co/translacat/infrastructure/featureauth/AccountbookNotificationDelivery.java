package jp.co.translacat.infrastructure.featureauth;

import jp.co.translacat.domain.support.enums.SupportNotificationType;
import jp.co.translacat.domain.support.enums.SupportTargetType;
import jp.co.translacat.domain.support.repository.SupportNotificationRepository;
import jp.co.translacat.domain.support.service.SupportNotificationService;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.repository.UserRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/** Core의 알림과 멱등 수신 기록을 같은 트랜잭션에서 확정한다. */
@Service
@ConditionalOnProperty(prefix = "translacat.feature-auth", name = "accountbook-enabled", havingValue = "true")
public class AccountbookNotificationDelivery {
    private final JdbcTemplate jdbc;
    private final UserRepository users;
    private final SupportNotificationRepository notifications;
    private final SupportNotificationService publisher;

    AccountbookNotificationDelivery(JdbcTemplate jdbc, UserRepository users,
            SupportNotificationRepository notifications, SupportNotificationService publisher) {
        this.jdbc = jdbc;
        this.users = users;
        this.notifications = notifications;
        this.publisher = publisher;
    }

    /**
     * 이미 처리한 동일 작업은 성공으로 응답한다. 다른 본문의 재사용은 상태 변경 없이 false를 반환한다.
     * 삭제되었거나 삭제 중인 사용자에게는 새 알림을 만들지 않으며 outbox 재전송에는 성공을 반환한다.
     *
     * @param event 내부 컨트롤러에서 작업 키·유효 기간을 검사한 이벤트
     * @return 이 이벤트를 수신했거나 같은 이벤트가 이전에 처리되면 true
     */
    @Transactional
    public boolean receive(AccountbookNotificationController.Event event) {
        // 작업 PK를 잠그고 수신 기록을 먼저 예약한다. 영향 행 수의 Connector/J 옵션에 의존하지 않는다.
        String hash = fingerprint(event);
        String deliveryId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO accountbook_analysis_notification_receipt(job_id, payload_hash, delivery_id)
                VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE job_id = job_id
                """, event.jobId(), hash, deliveryId);

        // 잠근 영수증으로 본문 충돌과 동일 재전송을 구별한다. 신규 수신만 사용자 조회와 알림 생성으로 이어진다.
        var receipt = jdbc.queryForObject("""
                SELECT payload_hash, delivery_id
                FROM accountbook_analysis_notification_receipt WHERE job_id = ? FOR UPDATE
                """, (row, index) -> new Receipt(row.getString(1), row.getString(2)), event.jobId());

        // 발급된 ID를 비교하기 전에 같은 작업 번호의 본문이 동일한지 확인한다.
        if (!hash.equals(receipt.payloadHash())) {
            return false;
        }
        if (!deliveryId.equals(receipt.deliveryId())) {
            return true;
        }

        // 계정 삭제와 같은 사용자 잠금으로 알림이 탈퇴 뒤에 다시 생성되는 것을 막는다.
        var user = users.findLockedById(event.userId()).filter(User::isActiveAccount);
        if (user.isPresent() && !notifications.existsByRecipient_IdAndTypeAndTargetTypeAndTargetIdAndReplyId(
                event.userId(), SupportNotificationType.SPENDING_ANALYSIS_COMPLETED,
                SupportTargetType.ACCOUNT_BOOK, event.bookId(), event.jobId())) {
            publisher.notifySpendingAnalysisCompleted(
                    event.userId(), event.bookId(), event.jobId(), event.start(), event.endExclusive());
        }
        return true;
    }

    // 타입으로 검증된 정수·날짜를 고정 순서로 묶어 동등한 재전송을 비교한다.
    private static String fingerprint(AccountbookNotificationController.Event event) {
        String payload = event.userId() + "|" + event.bookId() + "|" + event.start() + "|" + event.endExclusive();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(payload.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("Missing SHA-256", missing);
        }
    }

    private record Receipt(String payloadHash, String deliveryId) {}
}
