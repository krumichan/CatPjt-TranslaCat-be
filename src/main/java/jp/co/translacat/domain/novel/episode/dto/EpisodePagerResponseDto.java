package jp.co.translacat.domain.novel.episode.dto;

import jp.co.translacat.domain.novel.episode.model.EpisodePagerContext;
import lombok.Getter;

@Getter
public class EpisodePagerResponseDto {
    private String prevIdentifier;
    private String nextIdentifier;
    private String listIdentifier;

    /**
     * 회차 응답에 이전·다음·목록 식별자를 담는다. 이동 대상이 없는 값은 문맥의 null을 유지한다.
     */
    public static EpisodePagerResponseDto of(EpisodePagerContext context) {
        EpisodePagerResponseDto response = new EpisodePagerResponseDto();
        response.prevIdentifier = context.getPrevIdentifier();
        response.listIdentifier = context.getListIdentifier();
        response.nextIdentifier = context.getNextIdentifier();
        return response;
    }
}
