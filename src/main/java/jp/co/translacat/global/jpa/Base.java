package jp.co.translacat.global.jpa;

import jakarta.persistence.Column;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.PrePersist;
import jp.co.translacat.global.utils.SecurityUtil;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

@Slf4j
@Getter
@MappedSuperclass
@NoArgsConstructor
public class Base {
    public Base(String createdBy) {
        this.createdBy = createdBy;
    }

    @Column(length = 50, updatable = false) protected String createdBy;

    @Column(nullable = false, updatable = false) @CreationTimestamp protected LocalDateTime createdAt;

    /** 최초 영속화에 명시된 생성 주체가 없으면 현재 인증 주체를 사용하고, 조회 실패 시 SYSTEM으로 기록한다. */
    @PrePersist
    protected void prePersist() {
        if (this.createdBy == null) {
            try {
                this.createdBy = SecurityUtil.getAuditorIdentity();
            } catch (Exception e) {
                this.createdBy = "SYSTEM";
                //                log.warn("Unable to get current username for createdBy. Falling back to 'SYSTEM'.", e);
                log.warn("Unable to get current username for createdBy. Falling back to 'SYSTEM'.");
            }
        }
    }
}
