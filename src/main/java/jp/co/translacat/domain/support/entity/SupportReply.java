package jp.co.translacat.domain.support.entity;

import jakarta.persistence.*;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.global.jpa.Base;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Getter
@Table(name = "support_reply",
        indexes = { @Index(name = "idx_support_reply_inquiry_id", columnList = "inquiry_id,id") })
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SupportReply extends Base {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "inquiry_id", nullable = false)
    private SupportInquiry inquiry;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "author_id", nullable = false)
    private User author;

    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private Role authorRole;

    @Column private Long parentId;

    @Column(nullable = false) private int depth;

    @Column(nullable = false, columnDefinition = "TEXT") private String content;

    /** 문의와 작성자의 현재 역할 및 본문으로 답변을 만든다. 이전 답변에 연결될 때는 부모 ID와 한 단계 아래 깊이를 저장한다. */
    public static SupportReply create(
            SupportInquiry inquiry, User author, boolean admin, String content, SupportReply parent) {
        SupportReply reply = new SupportReply();
        reply.inquiry = inquiry;
        reply.author = author;
        reply.authorRole = admin ? Role.ADMIN : Role.USER;
        reply.content = content;

        // 본문을 채운 뒤 문의 서비스에서 확인한 부모에서만 연결과 깊이 값을 계산한다.
        reply.parentId = parent == null ? null : parent.getId();
        reply.depth = parent == null ? 0 : parent.getDepth() + 1;
        return reply;
    }
}
