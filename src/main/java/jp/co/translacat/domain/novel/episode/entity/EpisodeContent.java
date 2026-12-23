package jp.co.translacat.domain.novel.episode.entity;

import jakarta.persistence.*;
import jp.co.translacat.global.jpa.BaseAuditable;
import jp.co.translacat.global.utils.ValidationUtil;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Getter
@Table(
        name = "episode_content",
        uniqueConstraints = {
                @UniqueConstraint(columnNames = {"episode_id", "sequence"})
        },
        indexes = {
                @Index(columnList = "episode_id")
        })
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class EpisodeContent extends BaseAuditable {

    @Builder(access = AccessLevel.PRIVATE)
    private EpisodeContent(Episode episode, int sequence, String content, String contentJa, String contentKo) {
        this.episode = episode;
        this.sequence = sequence;
        this.content = content;
        this.contentJa = contentJa;
        this.contentKo = contentKo;
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "episode_id", nullable = false)
    private Episode episode;

    @Column
    private int sequence;

    @Column(columnDefinition = "TEXT")
    private String content;

    @Column(columnDefinition = "TEXT")
    private String contentJa;

    @Column(columnDefinition = "TEXT")
    private String contentKo;

    public static EpisodeContent create(Episode episode, int sequence, String content, String contentJa,
                                        String contentKo) {
        return EpisodeContent.builder()
                .episode(episode)
                .sequence(sequence)
                .content(content)
                .contentJa(contentJa)
                .contentKo(contentKo)
                .build();
    }

    public void updateContentJa(String contentJa) {
        this.contentJa = contentJa;
    }

    /**
     * 현재 회차의 본문 조각을 기존 번역으로 표시할 수 있는지 검사한다.
     * @return 비어 있지 않은 원문의 한국어 번역이 누락됐거나 기존 표시·번역 품질 조건을 통과하지 못했는지 여부
     */
    public boolean isTranslationRequired() {
        // 실질 원문이 있을 때만 저장된 번역과 일본어 표시를 검사한다.
        if (this.content == null || this.content.trim().replaceAll("[\\s\\u3000]", "").isEmpty()) {
            return false;
        }

        // 번역 누락을 먼저 확인해 품질 검사에 필요한 결과가 있는지 판별한다.
        if (!this.getContent().trim().isEmpty()
                && (this.getContentKo() == null || this.getContentKo().trim().isEmpty())) {
            return true;
        }

        // 일본어 표시의 비어 있는 읽기 표기는 재처리 대상으로 삼는다.
        if (this.getContentJa() != null && this.getContentJa().contains("()")) {
            return true;
        }

        // 마지막으로 한국어 번역의 일본어 비율이 허용 범위 안에 있는지 확인한다.
        if (ValidationUtil.calculateJapaneseRatio(this.getContentKo()) >= 0.1) {
            return true;
        }

        return false;
    }
}
