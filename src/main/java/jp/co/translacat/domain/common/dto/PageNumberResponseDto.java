package jp.co.translacat.domain.common.dto;

import jp.co.translacat.domain.common.model.PageNumberContext;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
public class PageNumberResponseDto {
    private Integer firstPage;
    private Integer prevPage;
    private Integer nextPage;
    private Integer lastPage;

    private Integer current;
    private List<Integer> pages;

    /** 계산된 페이지 문맥에서 첫·이전·현재·다음·마지막 위치와 링크 목록을 응답으로 복사한다. */
    public static PageNumberResponseDto of(PageNumberContext context) {
        PageNumberResponseDto response = new PageNumberResponseDto();
        response.setFirstPage(context.getFirst());
        response.setPrevPage(context.getPrev());
        response.setNextPage(context.getNext());
        response.setLastPage(context.getLast());

        // 네비게이션의 경계 값을 채운 뒤 현재 페이지와 목록을 동일 문맥에서 가져온다.
        response.setCurrent(context.getCurrent());
        response.setPages(context.getPages());
        return response;
    }
}
