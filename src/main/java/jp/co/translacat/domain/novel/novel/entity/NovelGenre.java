package jp.co.translacat.domain.novel.novel.entity;

import jakarta.persistence.*;
import jp.co.translacat.domain.novel.genre.entity.Genre;
import jp.co.translacat.global.jpa.BaseAuditable;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Getter
@Table(name = "genre_novel")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class NovelGenre extends BaseAuditable {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;

    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "novel_id", nullable = false) private Novel novel;

    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "genre_id", nullable = false) private Genre genre;

    /**
     * 작품과 장르를 연결하는 새 관계 엔티티를 만든다. 호출자가 작품의 관계 목록에 추가한다.
     */
    public static NovelGenre create(Novel novel, Genre genre) {
        NovelGenre novelGenre = new NovelGenre();
        novelGenre.novel = novel;
        novelGenre.genre = genre;
        return novelGenre;
    }
}
