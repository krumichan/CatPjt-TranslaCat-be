package jp.co.translacat.domain.support.entity;

import jakarta.persistence.*;
import jp.co.translacat.domain.support.enums.InquiryCategory;
import jp.co.translacat.domain.support.enums.InquiryStatus;
import jp.co.translacat.domain.support.exception.SupportException;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.global.jpa.BaseAuditable;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Getter
@Table(name = "support_inquiry",
        indexes =
        {
            @Index(name = "idx_support_inquiry_user_updated", columnList = "user_id,updated_at")
            , @Index(name = "idx_support_inquiry_status_updated", columnList = "status,updated_at")
        })
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SupportInquiry extends BaseAuditable {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(nullable = false, length = 200) private String title;

    @Column(nullable = false, columnDefinition = "TEXT") private String content;

    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private InquiryCategory category;

    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private InquiryStatus status;

    @Column(nullable = false) private int replyCount;

    @Column private Long relatedMessageId;

    /** 문의 작성자·본문·분류·선택 개인 메시지 ID를 담아 대기 상태의 엔티티를 만든다. */
    public static SupportInquiry create(
            User user, String title, String content, InquiryCategory category, Long relatedMessageId) {
        SupportInquiry inquiry = new SupportInquiry();
        inquiry.user = user;
        inquiry.title = title;
        inquiry.content = content;
        inquiry.category = category;
        inquiry.status = InquiryStatus.WAITING;
        inquiry.relatedMessageId = relatedMessageId;
        return inquiry;
    }

    /** 답변수를 올리고 작성자 역할에 따라 ANSWERED 또는 WAITING을 기록한다. 닫힌 문의는 상태 변경 전에 거절한다. */
    public void addReply(boolean admin) {
        // 종료 상태는 답변으로 암묵적으로 바꾸지 않고 명시적인 재개를 요구한다.
        if (status == InquiryStatus.CLOSED) {
            throw SupportException.closed();
        }

        status = admin ? InquiryStatus.ANSWERED : InquiryStatus.WAITING;
        replyCount++;
    }

    /** 문의를 종료하거나 닫힌 문의를 WAITING으로 재개한다. 그 밖의 전환은 업무 오류로 거절한다. */
    public void changeStatus(InquiryStatus requested) {
        // 답변 완료 여부는 답변 작성으로만 변경한다.
        if (requested != InquiryStatus.WAITING && requested != InquiryStatus.CLOSED) {
            throw SupportException.invalid("문의 상태는 종료 또는 재개로 변경할 수 있습니다.");
        }

        if (requested == InquiryStatus.WAITING && status != InquiryStatus.CLOSED) {
            throw SupportException.invalid("종료한 문의만 다시 열 수 있습니다.");
        }

        // 요청 상태와 현재 상태를 모두 검사한 후 저장될 상태를 바꾼다.
        status = requested;
    }
}
