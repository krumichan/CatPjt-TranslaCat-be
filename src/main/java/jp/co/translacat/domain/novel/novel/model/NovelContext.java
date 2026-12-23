package jp.co.translacat.domain.novel.novel.model;

import jp.co.translacat.domain.common.model.BaseContext;
import jp.co.translacat.domain.novel.novel.entity.Novel;
import jp.co.translacat.domain.novel.translation.model.TranslationUnit;
import lombok.*;

import java.util.List;
import java.util.Objects;

@Getter
@Builder
@ToString
@NoArgsConstructor
@AllArgsConstructor
public class NovelContext extends BaseContext<Novel> {
    private String identifier;
    private String authorIdentifier;
    private String genreText;

    private TranslationUnit title;
    private TranslationUnit author;
    private TranslationUnit status;
    private TranslationUnit synopsis;

    private boolean isShortStory;

    private int rank;

    /**
     * 제목·작가·상태·소개의 수집값을 기존 저장값에 대응시켜 필드별 번역 재사용을 판단할 입력을 만든다.
     * @param existing 저장된 작품. 최초 수집이면 null
     * @return 수집 필드별 원문·일본어 표시·한국어 번역 비교 정보
     */
    @Override
    protected List<TranslationComparison> getTranslationComparisons(Novel existing) {
        return List.of(TranslationComparison.builder()
                               .unit(title)
                               .dbRawJa(Objects.isNull(existing) ? null : existing.getTitle())
                               .dbJa(Objects.isNull(existing) ? null : existing.getTitleJa())
                               .dbKo(Objects.isNull(existing) ? null : existing.getTitleKo())
                               .build(),
                TranslationComparison.builder()
                        .unit(author)
                        .dbRawJa(Objects.isNull(existing) ? null : existing.getAuthor().getName())
                        .dbJa(Objects.isNull(existing) ? null : existing.getAuthor().getNameJa())
                        .dbKo(Objects.isNull(existing) ? null : existing.getAuthor().getNameKo())
                        .build(),
                TranslationComparison.builder()
                        .unit(status)
                        .dbRawJa(Objects.isNull(existing) ? null : existing.getStatus())
                        .dbJa(Objects.isNull(existing) ? null : existing.getStatusJa())
                        .dbKo(Objects.isNull(existing) ? null : existing.getStatusKo())
                        .build(),
                TranslationComparison.builder()
                        .unit(synopsis)
                        .dbRawJa(Objects.isNull(existing) ? null : existing.getSynopsis())
                        .dbJa(Objects.isNull(existing) ? null : existing.getSynopsisJa())
                        .dbKo(Objects.isNull(existing) ? null : existing.getSynopsisKo())
                        .build());
    }
}
