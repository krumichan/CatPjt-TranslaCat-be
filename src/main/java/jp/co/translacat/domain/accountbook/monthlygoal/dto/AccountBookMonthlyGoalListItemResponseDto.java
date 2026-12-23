package jp.co.translacat.domain.accountbook.monthlygoal.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import jp.co.translacat.domain.accountbook.common.serialization.DecimalStringSerializer;

import java.math.BigDecimal;
import java.math.RoundingMode;

public record AccountBookMonthlyGoalListItemResponseDto(Long id, Long accountBookId, Integer year, Integer month,
        @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal goalAmount,
        @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal expenseAmount,
        @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal remainingAmount, Integer usageRate,
        Boolean exceeded) {
    public AccountBookMonthlyGoalListItemResponseDto(
            Long id, Long accountBookId, Integer year, Integer month, BigDecimal goalAmount, BigDecimal expenseAmount) {
        this(id, accountBookId, year, month, goalAmount, normalizeExpenseAmount(expenseAmount),
                calculateRemainingAmount(goalAmount, expenseAmount), calculateUsageRate(goalAmount, expenseAmount),
                isExceeded(goalAmount, expenseAmount));
    }

    private static BigDecimal normalizeExpenseAmount(BigDecimal expenseAmount) {
        return expenseAmount == null ? BigDecimal.ZERO : expenseAmount;
    }

    // 필수 목표금액에서 지출을 뺀 남은 금액을 반환한다. 지출이 없거나 한도를 넘겼을 때의 결과를 각각 정규화한다.
    private static BigDecimal calculateRemainingAmount(BigDecimal goalAmount, BigDecimal expenseAmount) {
        BigDecimal normalizedExpenseAmount = normalizeExpenseAmount(expenseAmount);

        BigDecimal remainingAmount = goalAmount.subtract(normalizedExpenseAmount);

        return remainingAmount.max(BigDecimal.ZERO);
    }

    // 지출의 목표 대비 사용률을 반올림한 정수로 반환한다. 목표가 없거나 양수가 아니면 0이다.
    private static Integer calculateUsageRate(BigDecimal goalAmount, BigDecimal expenseAmount) {
        BigDecimal normalizedExpenseAmount = normalizeExpenseAmount(expenseAmount);

        if (goalAmount == null || goalAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return 0;
        }

        // 양수 목표임을 확인한 뒤 나누어 0으로 나누는 오류를 피하고 기존 반올림 단위를 유지한다.
        return normalizedExpenseAmount.multiply(BigDecimal.valueOf(100))
                .divide(goalAmount, 0, RoundingMode.HALF_UP)
                .intValue();
    }

    private static Boolean isExceeded(BigDecimal goalAmount, BigDecimal expenseAmount) {
        BigDecimal normalizedExpenseAmount = normalizeExpenseAmount(expenseAmount);

        return goalAmount != null && normalizedExpenseAmount.compareTo(goalAmount) > 0;
    }
}
