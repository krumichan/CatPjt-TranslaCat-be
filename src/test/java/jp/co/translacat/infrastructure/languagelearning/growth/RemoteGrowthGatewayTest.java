package jp.co.translacat.infrastructure.languagelearning.growth;

import jp.co.translacat.domain.languagelearning.growth.model.GrowthActivitySnapshot;
import jp.co.translacat.domain.languagelearning.growth.model.GrowthSnapshot;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningServiceException;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RemoteGrowthGatewayTest {
    // 성장 조회는 사용자와 필요한 키만 현재 LL에 전달하고 받은 스냅샷을 반환해야 한다.
    @Test
    void currentSnapshotUsesOnlyRemoteClientWithoutCoreDatabase() {
        // 준비: DataSource나 이관 저장소 없이 현재 조회 client만 조립한다.
        var client = mock(GrowthHttpClient.class);
        var expected = new GrowthSnapshot(123, null, List.of(), Map.of());
        when(client.snapshot(123, List.of("key"))).thenReturn(expected);

        // 실행
        var actual = gateway(client).snapshot(123L, List.of("key"));

        // 검증
        assertSame(expected, actual);
        verify(client).snapshot(123, List.of("key"));
        verifyNoMoreInteractions(client);
    }

    @Test
    void requiredRemoteClientCannotBeOmittedAtStartup() {
        // 준비 / 실행: 서비스 OFF 대신 누락된 필수 의존성을 생성 시점에 거부한다.
        var failure = assertThrows(NullPointerException.class, () -> new RemoteGrowthGateway(null));

        // 검증
        assertEquals("Growth HTTP client is required.", failure.getMessage());
    }

    // 같은 조회에서 두 번째 페이지의 revision이 바뀌면 첫 번째 페이지까지 포함한 부분 목록도 반환하지 않아야 한다.
    @Test
    void changedRevisionDoesNotReturnMixedPages() {
        // 준비: 현재 LL 결과가 페이지 사이에서 변경된 상태를 구성한다.
        var client = mock(GrowthHttpClient.class);
        var activity = mock(GrowthActivitySnapshot.class);
        var from = LocalDate.parse("2026-09-01");
        var to = LocalDate.parse("2026-09-27");
        when(client.activities(123, null, from, to, 0))
                .thenReturn(new GrowthHttpClient.ActivityPage(123, List.of(activity), 5L, "1"));
        when(client.activities(123, null, from, to, 5))
                .thenReturn(new GrowthHttpClient.ActivityPage(123, List.of(), null, "2"));

        // 실행
        var failure = assertThrows(
                LanguageLearningServiceException.class, () -> gateway(client).activities(123L, null, from, to));

        // 검증
        assertEquals("GROWTH_READ_CHANGED", failure.getErrorCode());
    }

    // 다음 커서가 현재와 같으면 추가 원격 호출을 시작하지 않고 실패하는지 확인한다.
    @Test
    void cursorMustAdvanceAcrossCurrentPages() {
        // 현재 커서 값이 다음 페이지에서도 그대로인 응답을 구성해 페이징이 제자리에서 반복되는 것을 검사한다.
        var client = mock(GrowthHttpClient.class);
        var date = LocalDate.parse("2026-09-27");
        when(client.activities(123, null, date, date, 0))
                .thenReturn(
                        new GrowthHttpClient.ActivityPage(123, List.of(mock(GrowthActivitySnapshot.class)), 0L, "1"));

        // 실행 및 검증
        assertThrows(IllegalStateException.class, () -> gateway(client).activities(123L, null, date, date));
        verify(client, times(1)).activities(123, null, date, date, 0);
    }

    private RemoteGrowthGateway gateway(GrowthHttpClient client) {
        return new RemoteGrowthGateway(client);
    }
}
