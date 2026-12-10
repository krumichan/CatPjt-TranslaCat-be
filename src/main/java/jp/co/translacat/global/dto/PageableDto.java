package jp.co.translacat.global.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jp.co.translacat.global.paging.Pagination;
import jp.co.translacat.global.utils.SortUtil;
import lombok.Getter;
import lombok.Setter;
import org.springframework.data.domain.PageRequest;

@Getter
@Setter
public class PageableDto {
    @Schema(hidden = true) private PageRequest pageRequest;
    private Pagination pagination;

    public PageableDto() {
        this.pagination = new Pagination();
        this.pageRequest = PageRequest.of(0, Integer.MAX_VALUE);
    }

    /** null이 아닌 조회 옵션을 저장하고 1부터 시작하는 API 페이지를 0 기반 PageRequest로 변환한다. */
    public void setPagination(Pagination pagination) {
        this.pagination = pagination;

        // 페이지 기능을 끈 요청은 같은 정렬로 전체 행 조회에 해당하는 크기를 사용한다.
        if (pagination.isPagingYn()) {
            int pageIndex = Math.max(0, pagination.getPage() - 1);
            this.pageRequest =
                    PageRequest.of(pageIndex, pagination.getPerPage(), SortUtil.getSort(pagination.getOrders()));
        } else {
            this.pageRequest = PageRequest.of(0, Integer.MAX_VALUE, SortUtil.getSort(pagination.getOrders()));
        }
    }

    @Schema(hidden = true)
    public int getPage() {
        return pageRequest.getPageNumber();
    }

    @Schema(hidden = true)
    public int getPageSize() {
        return pageRequest.getPageSize();
    }

    @Schema(hidden = true)
    public long getOffset() {
        return getPage() <= 0 ? 0 : (long) getPage() * getPageSize();
    }

    @Schema(hidden = true)
    public boolean isSorted() {
        return pageRequest.getSort().isSorted();
    }
}
