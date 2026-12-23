package jp.co.translacat.domain.accountbook.transaction.service;

import jp.co.translacat.domain.accountbook.transaction.dto.ReceiptPaymentItemDto;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ReceiptAmountPolicyTest {
    // 유형과 금액 및 선택적 중복 그룹으로 결제 관측값 한 건을 만든다.
    private ReceiptPaymentItemDto payment(String type, String amount, String group) {
        return new ReceiptPaymentItemDto(type, new BigDecimal(amount), type, group);
    }

    // 포인트가 포함된 영수증에서 동일 카드 상세를 한 번만 세어 실결제 5,020이 되는지 확인한다.
    @Test
    void papasuPointsAndRepeatedCardDetailProduce5020() {
        var result = ReceiptAmountPolicy.decide(new BigDecimal("7089"),
                List.of(payment("LOYALTY_POINTS", "2069", null), payment("CREDIT_CARD", "5020", "card-1"),
                        payment("CREDIT_CARD", "5020", "card-1")),
                null, BigDecimal.ZERO);

        // 합계가 맞는지 확인한 후 카드 상세가 중복 제거됐다는 경고와 후속 요청에 필요한 지문을 점검한다.
        assertThat(result.status()).isEqualTo("READY");
        assertThat(result.bookAmount()).isEqualByComparingTo("5020");
        assertThat(result.warnings()).contains("DUPLICATE_PAYMENT_DETAIL_COLLAPSED");
        assertThat(result.fingerprint()).matches("[a-f0-9]{64}");
    }

    // 합계와 결제 수단별 배분이 맞지 않으면 장부 금액을 확정하지 않고 검토 상태가 되는지 확인한다.
    @Test
    void mismatchedAllocationCannotBecomeARegistrationAmount() {
        var result = ReceiptAmountPolicy.decide(new BigDecimal("7089"),
                List.of(payment("LOYALTY_POINTS", "1000", null), payment("CREDIT_CARD", "5020", null)), null, null);
        assertThat(result.status()).isEqualTo("NEEDS_REVIEW");
        assertThat(result.bookAmount()).isNull();
    }

    // 카드 결제 총액이 구매 합계로 표시된 경우 사용 포인트를 뺀 실제 지급액을 확인한다.
    @Test
    void grossCardHeadingPlusPointsDerivesNetSettlement() {
        var result = ReceiptAmountPolicy.decide(new BigDecimal("7089"),
                List.of(payment("CREDIT_CARD", "7089", null), payment("LOYALTY_POINTS", "2069", null)), null, null);
        assertThat(result.status()).isEqualTo("READY");
        assertThat(result.bookAmount()).isEqualByComparingTo("5020");
        assertThat(result.warnings()).contains("GROSS_PAYMENT_LINE_REPLACED_BY_NET_SETTLEMENT");
    }

    // 구매 합계를 포인트로 모두 충당한 거래는 장부 등록 대상에서 제외되고 금액은 0이어야 한다.
    @Test
    void fullPointRedemptionIsExplicitlyExcluded() {
        var result = ReceiptAmountPolicy.decide(
                new BigDecimal("1000"), List.of(payment("LOYALTY_POINTS", "1000", null)), null, null);
        assertThat(result.status()).isEqualTo("EXCLUDED");
        assertThat(result.bookAmount()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    // 받은 현금과 거스름돈이 있으면 받은 현금 행을 또 더하지 않고 실제 지급액으로 계산하는지 확인한다.
    @Test
    void cashTenderedAndChangeOverrideTheTenderedCashObservation() {
        var result = ReceiptAmountPolicy.decide(new BigDecimal("9.00"), List.of(payment("CASH", "10.00", null)),
                new BigDecimal("10.00"), new BigDecimal("1.00"));
        assertThat(result.status()).isEqualTo("READY");
        assertThat(result.bookAmount()).isEqualByComparingTo("9.00");
        assertThat(result.warnings()).contains("CASH_TENDERED_NOT_DOUBLE_COUNTED");
    }

    // 합계가 같아도 결제 수단 미확정 항목이 포함되면 잘못된 카드 금액을 장부에 올리지 않는지 확인한다.
    @Test
    void uncertainAiAllocationCannotRestoreAnIncorrectBookAmount() {
        // 준비: AI가 세전 금액을 포인트로 잘못 분류한 항목을 UNKNOWN으로 전달한다.
        var items = List.of(
                new ReceiptPaymentItemDto("UNKNOWN", new BigDecimal("1080"), "今回買上金額(税抜) 1,080", "points1"),
                payment("CREDIT_CARD", "108", "card2"));

        // 실행: 합계가 맞아도 확정되지 않은 결제 수단을 서버에서 다시 계산한다.
        var result = ReceiptAmountPolicy.decide(new BigDecimal("1188"), items, null, null);

        // 검증: 잘못된 108엔이 환산·등록 가능한 금액으로 복구되지 않는다.
        assertThat(result.status()).isEqualTo("NEEDS_REVIEW");
        assertThat(result.bookAmount()).isNull();
        assertThat(result.warnings()).contains("INVALID_PAYMENT_ALLOCATION");
    }

    // 사용자가 확인한 원본 카드 실결제 금액은 다시 계산했을 때 등록 가능한 금액이 되는지 확인한다.
    @Test
    void confirmedCardCorrectionCanBeRecalculatedNormally() {
        // 준비 / 실행: 원본 확인 후 정정한 실제 카드 결제 금액을 사용한다.
        var result = ReceiptAmountPolicy.decide(
                new BigDecimal("1188"), List.of(payment("CREDIT_CARD", "1188", null)), null, null);

        // 검증: 과거 오분류와 무관하게 현재의 올바른 지급액을 환산할 수 있다.
        assertThat(result.status()).isEqualTo("READY");
        assertThat(result.bookAmount()).isEqualByComparingTo("1188");
    }
}
