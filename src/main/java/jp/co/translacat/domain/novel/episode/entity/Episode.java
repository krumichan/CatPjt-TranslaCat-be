package jp.co.translacat.domain.novel.episode.entity;

import jakarta.persistence.*;
import jp.co.translacat.domain.novel.novel.entity.Novel;
import jp.co.translacat.global.jpa.BaseAuditable;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.Objects;

@Entity
@Getter
@Table(name = "episode", uniqueConstraints = { @UniqueConstraint(columnNames = {"novel_id", "identifier"}) })
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Episode extends BaseAuditable {
    @Builder(access = AccessLevel.PRIVATE)
    private Episode(Novel novel, String identifier, String title, String titleJa, String titleKo) {
        this.novel = novel;
        this.identifier = identifier;
        this.title = title;
        this.titleJa = titleJa;
        this.titleKo = titleKo;
    }

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;

    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "novel_id", nullable = false) private Novel novel;

    @Column(length = 50, nullable = false) private String identifier;

    @Column(length = 2000) private String title;

    @Column(length = 2000) private String titleJa;

    @Column(length = 2000) private String titleKo;

    /**
     * 소속 작품과 외부 회차 식별자를 기준으로 제목 세 종류를 갖는 새 회차를 생성한다.
     * @throws IllegalArgumentException 플랫폼 회차 식별자가 없거나 비어 있을 때
     */
    public static Episode create(Novel novel, String identifier, String title, String titleJa, String titleKo) {
        if (Objects.isNull(identifier) || identifier.isBlank()) {
            throw new IllegalArgumentException("Identifier는 필수입니다.");
        }

        return Episode.builder()
                .novel(novel)
                .identifier(identifier)
                .title(title)
                .titleJa(titleJa)
                .titleKo(titleKo)
                .build();
    }

    /**
     * 기존 소속 작품과 제목을 입력과 비교해 값에 차이가 있을 때만 기존 엔티티를 갱신한다.
     * @return 엔티티에 변경을 반영했는지 여부
     */
    public boolean updateIfChanged(Novel novel, String title, String titleJa, String titleKo) {
        // 연관 작품과 모든 제목을 먼저 비교한다. 같은 수집 결과가 다시 들어오면 기존 상태를 유지한다.
        boolean changed = !Objects.equals(this.novel, novel)
                || !Objects.equals(this.title, title)
                || !Objects.equals(this.titleJa, titleJa)
                || !Objects.equals(this.titleKo, titleKo);

        if (changed) {
            this.update(novel, title, titleJa, titleKo);
        }

        return changed;
    }

    /**
     * 회차 식별자를 유지하고 소속 작품과 원문·일본어 표시·한국어 제목을 입력값으로 바꾼다.
     */
    public void update(Novel novel, String title, String titleJa, String titleKo) {
        this.novel = novel;

        this.title = title;
        this.titleJa = titleJa;
        this.titleKo = titleKo;
    }
}
