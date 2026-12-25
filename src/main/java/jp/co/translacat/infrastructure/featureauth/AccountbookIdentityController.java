package jp.co.translacat.infrastructure.featureauth;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.infrastructure.featureauth.AccountbookIdentityDirectory.AccountIdentity;
import jp.co.translacat.infrastructure.featureauth.AccountbookIdentityDirectory.AccountStatus;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 가계부가 Core 계정 테이블을 공유하지 않고 초대와 멤버 표시용 ID를 조회하도록 한다. */
@RestController
@RequestMapping("/internal/v1/accountbook/accounts")
@ConditionalOnProperty(prefix = "translacat.feature-auth", name = "accountbook-enabled", havingValue = "true")
public class AccountbookIdentityController {
    private final FeatureServiceKeys keys;
    private final AccountbookIdentityDirectory directory;

    AccountbookIdentityController(FeatureServiceKeys keys, AccountbookIdentityDirectory directory) {
        this.keys = keys;
        this.directory = directory;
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
        return lookup(directory.activeById(id));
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
        return lookup(directory.activeByPublicId(publicId));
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
        return lookup(directory.status(id));
    }

    /** 계정 조회 결과를 캐시 금지 헤더와 함께 기존 성공 또는 404 응답으로 변환한다. */
    private <T> ResponseEntity<T> lookup(Optional<T> result) {
        return result.map(value -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build());
    }

    /** 가계부 멤버의 일괄 표시 조회만 제공한다. 기존 단건 경로는 디렉터리가 처리한다. */
    @RestController
    @RequestMapping("/internal/v1/accountbook/accounts")
    @ConditionalOnProperty(prefix = "translacat.feature-auth", name = "accountbook-enabled", havingValue = "true")
    public static final class Batch {
        private static final int MAX_BATCH_SIZE = 100;
        private final FeatureServiceKeys keys;
        private final UserRepository users;

        Batch(FeatureServiceKeys keys, UserRepository users) {
            this.keys = keys;
            this.users = users;
        }

        /**
         * 가계부 전용 키로 요청한 최대 100개 계정의 공개 표시 정보를 한 번에 조회한다.
         * 없는 계정과 비활성 계정은 목록에서 생략한다. 반환 순서는 보장하지 않는다.
         */
        @GetMapping(path = "/0", params = "ids")
        public ResponseEntity<List<AccountIdentity>> byIds(@RequestParam("ids") List<String> requested,
                @RequestHeader(value = "X-API-KEY", required = false) String key) {
            if (!keys.isAccountbook(key)) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).build();
            }

            // 기존 내부 GET 권한을 사용한다. 유효한 계정이 될 수 없는 ID 0은 구버전에서 항상 404다.
            if (requested.isEmpty() || requested.size() > MAX_BATCH_SIZE) {
                return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
            }
            var ids = new ArrayList<Long>(requested.size());
            try {
                for (String raw : requested) {
                    long id = Long.parseLong(raw);
                    if (id <= 0) {
                        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
                    }
                    ids.add(id);
                }
            } catch (NumberFormatException error) {
                return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
            }

            // 실제 계정 조회는 한 번 수행하고, 기존 단건 표시와 같은 필드를 반환한다.
            var identities = users.findAllById(ids.stream().distinct().toList()).stream()
                    .filter(User::isActiveAccount)
                    .map(user -> new AccountIdentity(user.getId(), user.getPublicId(), user.getUsername()))
                    .toList();
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(identities);
        }
    }
}
