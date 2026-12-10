package jp.co.translacat.domain.novel.novel.entity;

import jakarta.persistence.*;
import jp.co.translacat.domain.novel.author.entity.Author;
import jp.co.translacat.domain.novel.genre.entity.Genre;
import jp.co.translacat.domain.novel.platform.entity.Platform;
import jp.co.translacat.global.jpa.BaseAuditable;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Entity
@Getter
@Table(name = "novel", uniqueConstraints = { @UniqueConstraint(columnNames = {"platform_id", "identifier"}) })
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Novel extends BaseAuditable {
    @Builder(access = AccessLevel.PRIVATE)
    private Novel(Platform platform, Genre genre, Author author, String identifier, String title, String titleJa,
            String titleKo, String status, String statusJa, String statusKo, String synopsis, String synopsisJa,
            String synopsisKo, boolean isShortStory) {
        this.platform = platform;
        this.genre = genre;
        this.author = author;
        this.identifier = identifier;
        this.title = title;
        this.titleJa = titleJa;
        this.titleKo = titleKo;
        this.status = status;
        this.statusJa = statusJa;
        this.statusKo = statusKo;
        this.synopsis = synopsis;
        this.synopsisJa = synopsisJa;
        this.synopsisKo = synopsisKo;
        this.isShortStory = isShortStory;
    }

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;

    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "platform_id", nullable = false) private Platform platform;

    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "genre_id", nullable = false) private Genre genre;

    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "author_id", nullable = false) private Author author;

    @Column(length = 50, nullable = false) private String identifier;

    @Column(length = 2000) private String title;

    @Column(length = 2000) private String titleJa;

    @Column(length = 2000) private String titleKo;

    @Column private String status;

    @Column private String statusJa;

    @Column private String statusKo;

    @Column(columnDefinition = "TEXT") private String synopsis;

    @Column(columnDefinition = "TEXT") private String synopsisJa;

    @Column(columnDefinition = "TEXT") private String synopsisKo;

    @Column private Boolean isShortStory;

    @OneToMany(mappedBy = "novel", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<NovelGenre> novelGenres = new ArrayList<>();

    private void addGenre(Genre genre) {
        NovelGenre novelGenre = NovelGenre.create(this, genre);
        this.novelGenres.add(novelGenre);
    }

    /**
     * 플랫폼 작품 식별자와 메타데이터를 가진 새 작품을 만든 뒤 엔티티에 초기 장르 관계를 추가한다.
     * @throws IllegalArgumentException 플랫폼 작품 식별자가 비어 있을 때
     */
    public static Novel create(Platform platform, Genre genre, Author author, String identifier, String title,
            String titleJa, String titleKo, String status, String statusJa, String statusKo, String synopsis,
            String synopsisJa, String synopsisKo, boolean isShortStory) {
        if (identifier == null || identifier.isBlank()) {
            throw new IllegalArgumentException("Identifier는 필수입니다.");
        }

        Novel newNovel = Novel.builder()
                                 .platform(platform)
                                 .genre(genre)
                                 .author(author)
                                 .identifier(identifier)
                                 .title(title)
                                 .titleJa(titleJa)
                                 .titleKo(titleKo)
                                 .status(status)
                                 .statusJa(statusJa)
                                 .statusKo(statusKo)
                                 .synopsis(synopsis)
                                 .synopsisJa(synopsisJa)
                                 .synopsisKo(synopsisKo)
                                 .isShortStory(isShortStory)
                                 .build();

        // 관계 행의 작품 참조가 생성된 엔티티를 가리키도록 작품을 완료한 뒤 초기 장르를 연결한다.
        newNovel.addGenre(genre);

        return newNovel;
    }

    /**
     * 기존 작품의 플랫폼 식별자와 장르 관계 목록을 유지한 채 장르·작가 참조와 다국어 메타데이터를 갱신한다.
     */
    public void update(Genre genre, Author author, String title, String titleJa, String titleKo, String status,
            String statusJa, String statusKo, String synopsis, String synopsisJa, String synopsisKo,
            boolean isShortStory) {
        this.genre = genre;
        this.author = author;

        this.title = title;
        this.titleJa = titleJa;
        this.titleKo = titleKo;

        this.status = status;
        this.statusJa = statusJa;
        this.statusKo = statusKo;

        this.synopsis = synopsis;
        this.synopsisJa = synopsisJa;
        this.synopsisKo = synopsisKo;

        this.isShortStory = isShortStory;
    }

    /**
     * 저장된 메타데이터와 현재 수집값이 다를 때 작품을 갱신한다.
     * @return 작품에 변경을 반영했는지 여부
     */
    public boolean updateIfChanged(Genre genre, Author author, String title, String titleJa, String titleKo,
            String status, String statusJa, String statusKo, String synopsis, String synopsisJa, String synopsisKo,
            boolean isShortStory) {
        // 연관 참조, 각 언어의 값과 단편 여부를 먼저 비교해 같은 입력으로 엔티티를 다시 쓰지 않는다.
        boolean changed = !Objects.equals(this.genre, genre)
                || !Objects.equals(this.author, author)
                || !Objects.equals(this.title, title)
                || !Objects.equals(this.titleJa, titleJa)
                || !Objects.equals(this.titleKo, titleKo)
                || !Objects.equals(this.status, status)
                || !Objects.equals(this.statusJa, statusJa)
                || !Objects.equals(this.statusKo, statusKo)
                || !Objects.equals(this.synopsis, synopsis)
                || !Objects.equals(this.synopsisJa, synopsisJa)
                || !Objects.equals(this.synopsisKo, synopsisKo)
                || this.isShortStory != isShortStory;

        if (changed) {
            this.update(genre, author, title, titleJa, titleKo, status, statusJa, statusKo, synopsis, synopsisJa,
                    synopsisKo, isShortStory);
        }

        return changed;
    }
}
