package jp.co.translacat.domain.user.deletion;

/** 선택된 분리판이 구 Core 정리 처리자의 현재 권한을 검증하는 계약이다. */
public interface NovelRetainedOwnership {
    /**
     * 현재 작업자가 원위치 처리를 수행할 수 있는지 확인한다.
     *
     * @throws IllegalStateException 등록된 보호 배치와 처리권을 확인할 수 없는 경우
     */
    void requireCoreOwner();
}
