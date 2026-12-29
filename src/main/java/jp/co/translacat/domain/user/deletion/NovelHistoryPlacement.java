package jp.co.translacat.domain.user.deletion;

/** Core의 원장 거래에서 외부 명령 없이 현재 원격 소설 적용 상태를 확인한다. */
interface NovelHistoryPlacement {
    /**
     * Core가 읽을 수 있는 제어 상태를 확인한다. 이 결과는 소설 처리 완료나 원격 준비의 증명이 아니다.
     *
     * @return 원격 운용 선택과 현재 Core 제어 상태가 맞으면 true
     */
    boolean allowsRemoteHistory();
}
