package jp.co.translacat.global.jpa;

import jakarta.persistence.Column;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.PreUpdate;
import jp.co.translacat.global.utils.SecurityUtil;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

@Slf4j
@Getter
@MappedSuperclass
public class BaseAuditable extends Base {
    @Column(length = 50) protected String updatedBy;

    @Column(nullable = false) @UpdateTimestamp protected LocalDateTime updatedAt;

    @Override
    protected void prePersist() {
        super.prePersist();
        this.fillUpdatedBy();
    }

    @PreUpdate
    protected void preUpdate() {
        this.fillUpdatedBy();
    }

    // 현재 인증 감사 주체를 기록한다. 인증이 없거나 조회할 수 없으면 영속화를 계속하고 SYSTEM을 남긴다.
    private void fillUpdatedBy() {
        try {
            this.updatedBy = SecurityUtil.getAuditorIdentity();
        } catch (NullPointerException e) {
            log.warn("No authentication found; 'updatedBy' will be set to 'SYSTEM'.");
            this.updatedBy = "SYSTEM";
        } catch (Exception e) {
            log.warn("Unable to get current username for updatedBy. Falling back to 'SYSTEM'.", e);
            this.updatedBy = "SYSTEM";
        }
    }
}
