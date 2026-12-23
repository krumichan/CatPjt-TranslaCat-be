package jp.co.translacat.infrastructure.featureauth;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.repository.UserRepository;
import org.springframework.stereotype.Service;

import java.util.Optional;

/** 가계부에 제공하는 계정 조회와 활성 계정의 표시 정책을 담당한다. */
@Service
class AccountbookIdentityDirectory {
    private final UserRepository users;

    AccountbookIdentityDirectory(UserRepository users) {
        this.users = users;
    }

    /** 멤버 표시용 ID로 활성 계정을 찾는다. 유효하지 않은 ID는 조회하지 않는다. */
    Optional<AccountIdentity> activeById(long id) {
        return active(byId(id));
    }

    /** 초대에 사용할 공개 ID의 활성 표시 정보를 읽는다. */
    Optional<AccountIdentity> activeByPublicId(String publicId) {
        return active(publicId.length() <= 20 ? users.findByPublicId(publicId) : Optional.empty());
    }

    /** 공유 장부 승계에 필요하므로 비활성 계정도 상태 응답에 포함한다. */
    Optional<AccountStatus> status(long id) {
        return byId(id).map(user -> new AccountStatus(user.getId(), user.isActiveAccount()));
    }

    private Optional<User> byId(long id) {
        return id > 0 ? users.findById(id) : Optional.empty();
    }

    /** 초대와 표시 조회에만 활성 상태를 적용하고 가계부에 필요한 필드로 제한한다. */
    private Optional<AccountIdentity> active(Optional<User> user) {
        return user.filter(User::isActiveAccount)
                .map(value -> new AccountIdentity(value.getId(), value.getPublicId(), value.getUsername()));
    }

    /** 가계부 UI가 사용 중인 표시 필드를 담는다. */
    public record AccountIdentity(long id, String publicId, String username) {}

    /** 승계 정책에 필요한 계정 ID와 활성 여부만 담는다. */
    public record AccountStatus(long userId, boolean active) {}
}
