package jp.co.translacat.domain.accountbook.analysis.service;

import com.fasterxml.jackson.databind.json.JsonMapper;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos.*;
import jp.co.translacat.domain.accountbook.transaction.dto.AccountBookTransactionResponseDto;
import jp.co.translacat.infrastructure.client.ai.server.AiServerClient;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SpendingAnalysisServiceTest {
    final SpendingAnalysisSnapshotService snapshots = mock(SpendingAnalysisSnapshotService.class);
    final AiServerClient ai = mock(AiServerClient.class);
    final SpendingAnalysisHistoryService history = mock(SpendingAnalysisHistoryService.class);
    final SpendingAnalysisService service = new SpendingAnalysisService(snapshots, ai, history);
    final Request request = new Request(PeriodType.MONTHLY, 2026, 10, "ko", "필수 약 구입");

    // 지정 거래 수와 정밀한 원본 금액을 갖는 합성 스냅샷을 만든다. 응답 검사용 거래 참조와 지문도 고정한다.
    private SpendingAnalysisSnapshotService.Prepared prepared(long count) throws Exception {
        var mapper = JsonMapper.builder().findAndAddModules().build();
        var transaction = mapper.readValue("""
                {"id":91,"accountBookId":1,"type":"EXPENSE","title":"필수 약 구입",
                 "storeName":"Pharmacy","category":"생활","amount":"9007199254740993.125",
                 "transactionDate":"2026-10-12","memo":"처방약"}
                """, AccountBookTransactionResponseDto.class);
        var input = new AiRequest(PeriodType.MONTHLY, 2026, 10, "ko", "KWD", 3, LocalDate.of(2026, 10, 1),
                LocalDate.of(2026, 11, 1), transaction.amount().toPlainString(), count,
                new Coverage(count, count, false, null), null, request.comment(), List.of());
        return new SpendingAnalysisSnapshotService.Prepared(input, Map.of("tx-1", transaction), "fingerprint");
    }

    // 주어진 거래 참조만 바꾼 공급자 분석 응답을 반환한다. 정상과 오류 참조에서 다른 필드는 동일하다.
    private AiResponse generated(List<String> refs) {
        return new AiResponse("거래 목적을 확인하고 조정할 지출을 검토하세요.",
                List.of(new AiFinding("약 구입 확인",
                        "10월 12일 필수 약 구입 거래는 처방약 메모가 있어 필수 지출로 보입니다.",
                        "필수 약은 유지하고 중복 구매만 확인하세요.", null, "복용 주기는 알 수 없습니다.", refs)));
    }

    // 공급자가 지정한 거래 참조를 권한 있는 스냅샷에서만 찾고 원본 식별자와 큰 소수 금액이 유지되는지 확인한다.
    @Test
    void evidenceIsEnrichedFromAuthorizedSnapshotAndMoneyRemainsExact() throws Exception {
        // 준비
        var prepared = prepared(1);
        when(snapshots.prepare(1L, 2L, request)).thenReturn(prepared);
        when(ai.callSpendingAnalysis(prepared.input())).thenReturn(generated(List.of("tx-1")));
        when(snapshots.current(1L, 2L, request))
                .thenReturn(new SnapshotInfo("fingerprint", 1, prepared.input().totalExpense()));

        // 실행
        var response = service.generate(1L, 2L, request, true, () -> true);

        // 검증: 공급자가 금액이나 임의 거래를 응답에 삽입할 수 없다.
        assertThat(response.findings()).singleElement().satisfies(item -> {
            assertThat(item.evidenceAmount()).isEqualTo("9007199254740993.125");
            assertThat(item.evidenceTransactions())
                    .extracting(AccountBookTransactionResponseDto::id)
                    .containsExactly(91L);
        });
        assertThat(response.contextComment()).isEqualTo(request.comment());
        verify(ai, times(1)).callSpendingAnalysis(prepared.input());
    }

    // 현행 응답 한도 이내인 24개 항목을 보존하고 각 결과에 기존 거래 근거를 붙이는지 확인한다.
    @Test
    void acceptsMoreThanEightFindingsWhenTheAiResponseFitsTheNewLimit() throws Exception {
        // 준비: BE에서 기존 8개 상한을 넘는 월별 응답의 근거 검증을 검사한다.
        var prepared = prepared(1);
        when(snapshots.prepare(1L, 2L, request)).thenReturn(prepared);
        var findings = IntStream.range(0, 24)
                               .mapToObj(index
                                       -> new AiFinding("검토할 선택 " + index,
                                               "선택 기간의 실제 거래 내역을 근거로 다음번에 조정할 여지를 설명합니다.",
                                               "다음 구매에서 실제 필요를 유지하며 대안을 비교하세요.", null, null,
                                               List.of("tx-1")))
                               .toList();
        when(ai.callSpendingAnalysis(prepared.input()))
                .thenReturn(new AiResponse(
                        "실제 거래를 근거로 정리한 월별 결과입니다.", findings, "recurring-choice-v6", null));
        when(snapshots.current(1L, 2L, request))
                .thenReturn(new SnapshotInfo("fingerprint", 1, prepared.input().totalExpense()));

        // 실행 / 검증
        var response = service.generate(1L, 2L, request, true, () -> true);
        assertThat(response.findings()).hasSize(24);
        assertThat(response.findings().getLast().evidenceTransactions()).hasSize(1);
        assertThat(response.snapshotAt()).isNotNull();
    }

    // 알 수 없거나 중복되거나 null인 근거 거래 참조에는 502가 반환돼야 한다.
    @Test
    void unknownDuplicateAndNullEvidenceReferencesAreRejected() throws Exception {
        // 같은 스냅샷을 유지한 채 입력 근거의 미등록·중복·null 세 경우를 각각 검사한다.
        var prepared = prepared(1);
        when(snapshots.prepare(1L, 2L, request)).thenReturn(prepared);
        for (var refs : List.of(List.of("tx-999"), List.of("tx-1", "tx-1"), Arrays.asList((String) null))) {
            when(ai.callSpendingAnalysis(prepared.input())).thenReturn(generated(refs));

            // 실행 / 검증
            assertThatThrownBy(() -> service.generate(1L, 2L, request, true, () -> true))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        }
    }

    // 동기 분석에서 현재 거래 지문이 바뀌면 외부 호출을 반복하지 않고 오래된 스냅샷 충돌로 반환하는지 확인한다.
    @Test
    void changedSnapshotDiscardsPaidResultWithoutRetry() throws Exception {
        // 외부 응답 자체는 유효하게 두고 현재 거래 지문만 달라지도록 만들어 동기 결과의 재검사를 확인한다.
        var prepared = prepared(1);
        when(snapshots.prepare(1L, 2L, request)).thenReturn(prepared);
        when(ai.callSpendingAnalysis(prepared.input())).thenReturn(generated(List.of("tx-1")));
        when(snapshots.current(1L, 2L, request)).thenReturn(new SnapshotInfo("changed", 1, "100"));

        // 실행 / 검증
        assertThatThrownBy(() -> service.generate(1L, 2L, request, true, () -> true))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                    assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(error.getReason()).isEqualTo("STALE_SNAPSHOT");
                });
        verify(ai, times(1)).callSpendingAnalysis(prepared.input());
    }

    // 백그라운드 작업은 공급자 호출 전 취소될 수 있고 성공 결과는 접수한 거래 데이터의 지문을 보존해야 한다.
    @Test
    void backgroundResultUsesTheOriginalSnapshotAndCanStopBeforeCallingAi() throws Exception {
        // 준비
        var prepared = prepared(1);
        when(snapshots.prepare(1L, 2L, request)).thenReturn(prepared);
        when(ai.callSpendingAnalysis(prepared.input())).thenReturn(generated(List.of("tx-1")));

        // 실행 / 검증: 취소 확인 뒤에만 공급자를 호출하고, 실행 시작 때 사용한 지문을 반환한다.
        assertThatThrownBy(() -> service.generate(1L, 2L, request, false, () -> false))
                .isInstanceOf(java.util.concurrent.CancellationException.class);
        verifyNoInteractions(ai);

        // 취소 때문에 이전 호출이 시작되지 않았음을 확인한 뒤 새 실행에서 백그라운드의 지문 계약을 확인한다.
        assertThat(service.generate(1L, 2L, request, false, () -> true).snapshotFingerprint()).isEqualTo("fingerprint");
        verify(snapshots, never()).current(1L, 2L, request);
    }

    // 접근 거부와 거래가 없는 기간에서는 외부 공급자 호출이 시작되지 않는지 확인한다.
    @Test
    void accessFailureAndEmptyPeriodNeverCallProvider() throws Exception {
        // 준비: 먼저 권한 실패를 확인한다.
        when(snapshots.prepare(1L, 2L, request)).thenThrow(new IllegalArgumentException("No access"));

        // 실행 / 검증
        assertThatThrownBy(() -> service.generate(1L, 2L, request, true, () -> true))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(ai);

        // 준비: 빈 기간은 정상 빈 결과로 반환한다.
        reset(snapshots);
        when(snapshots.prepare(1L, 2L, request)).thenReturn(prepared(0));

        // 실행 / 검증
        assertThat(service.generate(1L, 2L, request, true, () -> true).findings()).isEmpty();
        verifyNoInteractions(ai);
    }

    // 외부 분석 실패는 한 번만 호출하고 공백 요약이 있는 성공 응답도 계약 오류로 처리하는지 확인한다.
    @Test
    void providerFailureIsNotRetriedAndBlankGeneratedTextIsRejected() throws Exception {
        // 준비
        var prepared = prepared(1);
        when(snapshots.prepare(1L, 2L, request)).thenReturn(prepared);
        when(ai.callSpendingAnalysis(prepared.input())).thenThrow(new RuntimeException("provider unavailable"));

        // 실행 / 검증
        assertThatThrownBy(() -> service.generate(1L, 2L, request, true, () -> true))
                .isInstanceOf(ResponseStatusException.class);
        verify(ai, times(1)).callSpendingAnalysis(prepared.input());

        // 준비 / 실행 / 검증: 구조만 맞는 빈 문자열도 유효한 분석으로 취급하지 않는다.
        reset(ai);
        when(ai.callSpendingAnalysis(prepared.input())).thenReturn(new AiResponse(" ", List.of()));
        assertThatThrownBy(() -> service.generate(1L, 2L, request, true, () -> true))
                .isInstanceOf(ResponseStatusException.class);
    }
}
