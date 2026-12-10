package jp.co.translacat.domain.user.entity;

import jakarta.persistence.*;
import jp.co.translacat.domain.novel.platform.entity.Platform;
import jp.co.translacat.domain.user.enums.RecentViewType;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

@Entity
@Getter
@Setter
@Table(name = "recent_view",
        uniqueConstraints =
        { @UniqueConstraint(columnNames = {"user_id", "platform_id", "recent_view_type", "novel_id", "episode_id"}) })
@NoArgsConstructor
public class RecentView {
    @Builder(access = AccessLevel.PROTECTED)
    private RecentView(User user, Platform platform, RecentViewType recentViewType, String novelId, String episodeId,
            String title, String titleJa, String titleKo, String titleEn, String targetLanguage) {
        this.user = user;
        this.platform = platform;
        this.recentViewType = recentViewType;
        this.novelId = novelId;
        this.episodeId = episodeId;
        this.title = title;
        this.titleJa = titleJa;
        this.titleKo = titleKo;
        this.titleEn = titleEn;
        this.targetLanguage = targetLanguage;
    }

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;

    @ManyToOne @JoinColumn(name = "user_id", nullable = false) private User user;

    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "platform_id", nullable = false) private Platform platform;

    @Enumerated(EnumType.STRING) @Column(nullable = false) private RecentViewType recentViewType;

    @Column(nullable = false) private String novelId;

    @Column private String episodeId;

    @Column(length = 2000) private String title;

    @Column(length = 2000) private String titleJa;

    @Column(length = 2000) private String titleKo;

    @Column(length = 2000) private String titleEn;

    @Column(nullable = false, length = 2) private String targetLanguage = "ko";

    @Column(nullable = false) @CreationTimestamp private LocalDateTime viewedAt;

    public static RecentView create(User user, Platform platform, RecentViewType recentViewType, String novelId,
            String episodeId, String title, String titleJa, String titleKo) {
        return create(user, platform, recentViewType, novelId, episodeId, title, titleJa, titleKo, null, "ko");
    }

    /**
     * 새 열람 행을 사용자와 플랫폼·작품에 묶고 방문한 대상 언어의 번역 제목을 저장한다.
     * @param user 열람 기록을 소유할 사용자
     * @param platform 작품 플랫폼
     * @param recentViewType 열람 항목 종류
     * @param novelId 작품 ID
     * @param episodeId 회차 ID 또는 작품 단위 조회의 null
     * @param title 기본 표시 제목
     * @param titleJa 일본어 제목
     * @param titleKo 한국어 제목
     * @param titleEn 영어 제목
     * @param targetLanguage 현재 대상 번역 언어
     * @return 호출자가 저장할 열람 행
     */
    public static RecentView create(User user, Platform platform, RecentViewType recentViewType, String novelId,
            String episodeId, String title, String titleJa, String titleKo, String titleEn, String targetLanguage) {
        String target = jp.co.translacat.novel.domain.NovelTargetLanguage.normalize(targetLanguage);
        // 새 영어 방문은 한국어 제목으로 위장하지 않는다. 번역이 없으면 원제와 함께 보존한다.
        return RecentView.builder()
                .user(user)
                .platform(platform)
                .recentViewType(recentViewType)
                .novelId(novelId)
                .episodeId(episodeId)
                .title(title)
                .titleJa(titleJa)
                .titleKo("ko".equals(target) ? titleKo : null)
                .titleEn("en".equals(target) && hasTitle(titleEn) ? titleEn : null)
                .targetLanguage(target)
                .build();
    }

    public void update(String title, String titleJa, String titleKo) {
        update(title, titleJa, titleKo, null, "ko");
    }

    /**
     * 알려진 제목을 보존하면서 최신 번역 제목과 방문 언어·시각을 갱신한다.
     * @param title 기본 표시 제목
     * @param titleJa 새 일본어 제목
     * @param titleKo 새 한국어 제목
     * @param titleEn 새 영어 제목
     * @param targetLanguage 이번 열람의 번역 대상 언어
     */
    public void update(String title, String titleJa, String titleKo, String titleEn, String targetLanguage) {
        String target = jp.co.translacat.novel.domain.NovelTargetLanguage.normalize(targetLanguage);
        // 같은 책의 기존 최근 기록을 갱신하되 다른 언어의 제목은 유지한다.
        // 원제 정보가 없는 내부 reader 호출도 이미 저장한 원문을 지우지 않는다.
        if (hasTitle(title))
            this.title = title;
        if (hasTitle(titleJa))
            this.titleJa = titleJa;

        // 원문 필드를 반영한 뒤 현재 언어의 번역 제목만 검사해 다른 언어의 저장 값을 보존한다.
        if ("en".equals(target)) {
            if (hasTitle(titleEn))
                this.titleEn = titleEn;
        } else if (hasTitle(titleKo)) {
            // 원문만 가진 한국어 reader 재진입도 이미 알려진 번역 제목을 지우지 않는다.
            this.titleKo = titleKo;
        }

        // 제목의 유무와 관계없이 마지막 방문 언어와 시각은 갱신한다.
        this.targetLanguage = target;
        this.viewedAt = LocalDateTime.now();
    }

    public String getTargetLanguage() {
        return targetLanguage == null ? "ko" : targetLanguage;
    }

    private static boolean hasTitle(String value) {
        return value != null && !value.isBlank();
    }
}
