package jp.co.translacat.infrastructure.featureauth;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.repository.UserRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;

/** 가계부가 Core 계정 테이블을 공유하지 않고 초대와 멤버 표시용 ID를 조회하도록 한다. */
@RestController
@RequestMapping("/internal/v1/accountbook/accounts")
@ConditionalOnProperty(prefix = "translacat.feature-auth", name = "accountbook-enabled", havingValue = "true")
public class AccountbookIdentityController {
    private final FeatureServiceKeys keys;
    private final UserRepository users;

    AccountbookIdentityController(FeatureServiceKeys keys, UserRepository users) {
        this.keys = keys;
        this.users = users;
    }

    /**
     * 가계부가 멤버를 표시할 때 현재 활성 계정의 공개 정보를 읽는다.
     *
     * @param id 기존 Core 계정 ID
     * @param key 가계부 전용 내부 호출 키
     * @return 활성 계정의 ID·공개 ID·표시명, 없는 계정은 404, 잘못된 호출 키는 403
     */
    @GetMapping("/{id}")
    public ResponseEntity<AccountIdentity> byId(
            @PathVariable long id, @RequestHeader(value = "X-API-KEY", required = false) String key) {
        if (!keys.isAccountbook(key)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).build();
        }
        return identity(id > 0 ? users.findById(id) : Optional.empty());
    }

    /**
     * 가계부 초대가 지정한 공개 ID의 활성 계정을 조회한다.
     *
     * @param publicId 기존 사용자에게 공개된 ID
     * @param key 가계부 전용 내부 호출 키
     * @return 활성 계정의 표시 정보, 없는 계정은 404, 잘못된 호출 키는 403
     */
    @GetMapping("/by-public-id/{publicId}")
    public ResponseEntity<AccountIdentity> byPublicId(
            @PathVariable String publicId, @RequestHeader(value = "X-API-KEY", required = false) String key) {
        if (!keys.isAccountbook(key)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).build();
        }
        return identity(publicId.length() <= 20 ? users.findByPublicId(publicId) : Optional.empty());
    }

    /**
     * 공유 장부 승계 전에 후보 계정이 현재 활성인지 확인한다. 계정이나 장부는 갱신하지 않는다.
     *
     * @param id 가계부가 가지고 있는 Core 계정 ID
     * @param key 가계부에서 Core로 보내는 키
     * @return 계정의 ID와 활성 여부, 미존재는 404, 잘못된 키는 403
     */
    @GetMapping("/{id}/status")
    public ResponseEntity<AccountStatus> status(@PathVariable("id") long id,
            @RequestHeader(value = "X-API-KEY", required = false) String key) {
        if (!keys.isAccountbook(key)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).build();
        }
        Optional<User> user = id > 0 ? users.findById(id) : Optional.empty();
        return user.map(value -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .body(new AccountStatus(value.getId(), value.isActiveAccount())))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    // 삭제 중이거나 삭제된 사용자는 초대·활성 조회 대상으로 되살리지 않는다.
    private ResponseEntity<AccountIdentity> identity(Optional<User> user) {
        return user.filter(User::isActiveAccount)
                .map(value -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .body(new AccountIdentity(value.getId(), value.getPublicId(), value.getUsername())))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    /** 가계부 UI가 사용 중인 표시 필드만 반환한다. */
    public record AccountIdentity(long id, String publicId, String username) {}

    /** 승계 정책에 필요한 계정 ID와 ACTIVE 여부만 포함하는 내부 응답이다. */
    public record AccountStatus(long userId, boolean active) {}
}
