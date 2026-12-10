package jp.co.translacat.domain.user.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Entity
@Getter
@Setter
@Table(name = "user_allowed")
@NoArgsConstructor
public class UserAllowed {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;

    @Column(nullable = false, unique = true) private String email;

    @Column private LocalDateTime startedAt;

    @Column private LocalDateTime expiredAt;

    @Column private boolean isActive = true;

    /**
     * 현재 시각의 사용자 접근 허용 기간을 검사한다.
     * @return 활성 상태이고 시작 전이나 만료 뒤가 아니면 true
     */
    public boolean isAccessible() {
        if (!isActive)
            return false;

        // 활성 상태를 먼저 확인하고 하나의 기준 시각을 사용해 방문 가능 범위의 양 끝을 판단한다.
        LocalDateTime now = LocalDateTime.now();

        if (startedAt != null && now.isBefore(startedAt)) {
            return false;
        }

        return expiredAt == null || !now.isAfter(expiredAt);
    }
}
