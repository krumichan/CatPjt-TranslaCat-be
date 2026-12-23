package jp.co.translacat.domain.novelgateway;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class NovelReaderCommandServiceTest {
    // 유효한 부분 복구만 서버가 확인한 계정과 회차로 위임되고 작업·구간 식별자 오류는 입력 단계에서 거부되어야 한다.
    @Test
    void repairForwardsOnlyValidatedScopeAndKeepsActorServerOwned() {
        // 준비
        var embedded = mock(NovelEmbeddedService.class);
        var service = new NovelReaderCommandService(embedded);
        var address = new NovelReaderAddress("syosyetu", "n123aa", "1");
        var request = new NovelReaderCommandService.RepairRequest("revision", "repair-request", "segment-1");

        // 실행 및 검증
        service.repair(12L, address, "job_1", request);
        verify(embedded).repair(12L, address, "job_1", request);

        // 정상 위임 인자를 검증한 뒤 잘못된 식별자가 입력 경계에 걸리는지 각각 확인한다.
        assertThatThrownBy(() -> service.repair(12L, address, "../job", request)).hasMessage("NOVEL_REQUEST_INVALID");
        assertThatThrownBy(() -> new NovelReaderCommandService.RepairRequest("revision", "key", "../segment"))
                .hasMessage("NOVEL_REQUEST_INVALID");
    }

    // 취소는 검증된 계정과 회차, 작업 ID로만 위임해야 한다.
    @Test
    void cancellationPreservesActorAndEpisodeAndRejectsPathInjection() {
        // 준비
        var embedded = mock(NovelEmbeddedService.class);
        var service = new NovelReaderCommandService(embedded);
        var address = new NovelReaderAddress("syosyetu", "n123aa", "1");

        // 실행 및 검증: 요청 body에서 사용자나 작업 주소를 받지 않는다.
        for (String invalid : new String[] {null, "", "../job", "job/cancel", "job?actor=2"}) {
            assertThatThrownBy(() -> service.cancel(12L, address, invalid)).hasMessage("NOVEL_REQUEST_INVALID");
        }
        verifyNoInteractions(embedded);

        // 유효하지 않은 요청이 위임되지 않았음을 확인한 뒤 정상 ID로 같은 취소 경로를 실행한다.
        service.cancel(12L, address, "job_1");
        verify(embedded).cancel(12L, address, "job_1");
    }
}
