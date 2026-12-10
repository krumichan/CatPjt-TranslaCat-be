package jp.co.translacat.infrastructure.featureauth;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/** 독립 가계부의 분석 알림 outbox를 Core의 알림 소유 경계에 연결한다. */
@RestController
@ConditionalOnProperty(prefix = "translacat.feature-auth", name = "accountbook-enabled", havingValue = "true")
public class AccountbookNotificationController {
    private final FeatureServiceKeys keys;
    private final AccountbookNotificationDelivery delivery;

    AccountbookNotificationController(FeatureServiceKeys keys, AccountbookNotificationDelivery delivery) {
        this.keys = keys;
        this.delivery = delivery;
    }

    /**
     * 분석 작업 ID와 같은 멱등 키를 요구하고 알림 처리 트랜잭션이 끝난 뒤 204를 반환한다.
     * 잘못된 호출 키는 403, 유효하지 않은 본문·멱등 키는 400, 동일 ID의 다른 이벤트는 409다.
     *
     * @param key 가계부에서 Core로 들어오는 전용 서비스 키
     * @param requestKey `accountbook-analysis-<jobId>` 형식의 안정적인 요청 키
     * @param event 확정한 작업·수신자·가계부와 종료일 제외 기간
     * @return 처리 결과. 같은 이벤트의 유실된 응답을 재요청하면 같은 204를 돌려준다.
     */
    @PostMapping(path = "/internal/v1/accountbook/analysis-notifications", consumes = "application/json")
    public ResponseEntity<Void> receive(
            @RequestHeader(name = "X-API-KEY", required = false) String key,
            @RequestHeader(name = "Idempotency-Key", required = false) String requestKey,
            @RequestBody Event event) {
        // 가계부 전용 호출을 확인한 뒤에만 이벤트와 멱등 키를 평가한다.
        if (!keys.isAccountbook(key)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).build();
        }

        // 호출자가 전달한 키가 작업 ID에서 유도한 값과 일치해야, 한 작업의 알림을 같은 요청으로 재시도할 수 있다.
        if (event == null
                || event.jobId() <= 0 || event.userId() <= 0 || event.bookId() <= 0
                || event.start() == null || event.endExclusive() == null
                || !event.start().isBefore(event.endExclusive())
                || !("accountbook-analysis-" + event.jobId()).equals(requestKey)) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        }

        // 저장 처리가 반환된 뒤 완료 또는 충돌 응답을 보낸다. 재시도는 같은 전달 경계에서 처리한다.
        return ResponseEntity.status(delivery.receive(event) ? HttpStatus.NO_CONTENT : HttpStatus.CONFLICT)
                .cacheControl(CacheControl.noStore()).build();
    }

    /** 가계부가 원장에서 커밋한 알림의 최소 payload다. */
    public record Event(long jobId, long userId, long bookId, LocalDate start, LocalDate endExclusive) {}
}
