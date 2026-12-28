package catalog;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.novel.platform.entity.Platform;
import org.hibernate.annotations.Immutable;

/** 복원 검증이 끝난 이력 사이트 ID와 코드만 읽는다. 플랫폼 메타데이터는 복사하지 않는다. */
@Entity
@Immutable
@Table(name = "recent_site")
public class RecentSite {
    @Id
    private Long id;

    @Column(nullable = false, unique = true, length = 32)
    private String code;

    @Transient
    private Platform source;

    // JPA가 이력 참조를 읽을 때 사용한다.
    protected RecentSite() {}

    /**
     * 기존 팩토리에서 넘긴 식별자를 참조한다. 이 객체로 신규 사이트를 저장하지 않는다.
     * @param platform 원래 서비스가 확인한 플랫폼
     */
    public RecentSite(Platform platform) {
        this.id = java.util.Objects.requireNonNull(platform.getId());
        this.source = platform;
    }

    /**
     * 이미 읽은 참조를 DTO에 필요한 값으로 바꾼다.
     * @return 이력에 고정된 사이트. URL이나 원본 서비스 상태를 포함하지 않는다.
     */
    public Platform reference() {
        return source != null ? source : Platform.historyReference(id, PlatformCode.valueOf(code));
    }
}
