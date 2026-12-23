package jp.co.translacat.domain.novel.ranking.novel.dto;

import jp.co.translacat.domain.common.dto.PageNumberResponseDto;
import jp.co.translacat.domain.common.model.PageNumberContext;
import jp.co.translacat.domain.novel.novel.model.NovelContext;
import lombok.Getter;
import lombok.Setter;

import java.util.Comparator;
import java.util.List;

@Getter
@Setter
public class NovelRankingPageResponseDto {
    private PageNumberResponseDto pageInfo;
    private List<NovelRankingResponseDto> rankings;

    /**
     * 플랫폼이 반환한 페이지 이동 정보와 작품을 순위 오름차순으로 변환한다.
     */
    public static NovelRankingPageResponseDto of(
            PageNumberContext pageNumberContext, List<NovelContext> novelContexts) {
        NovelRankingPageResponseDto response = new NovelRankingPageResponseDto();
        response.setPageInfo(PageNumberResponseDto.of(pageNumberContext));

        // 페이지 이동 정보와 작품 목록을 따로 구성한다. 수집 배열 순서에 관계없이 순위값으로 정렬한다.
        response.setRankings(novelContexts.stream()
                        .sorted(Comparator.comparingInt(NovelContext::getRank))
                        .map(NovelRankingResponseDto::of)
                        .toList());
        return response;
    }
}
