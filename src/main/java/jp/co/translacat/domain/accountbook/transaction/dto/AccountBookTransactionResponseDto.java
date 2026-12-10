package jp.co.translacat.domain.accountbook.transaction.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import jp.co.translacat.domain.accountbook.common.serialization.DecimalStringSerializer;
import jp.co.translacat.domain.accountbook.transaction.entity.AccountBookTransaction;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionSourceType;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionType;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;

public record AccountBookTransactionResponseDto(Long id, Long accountBookId, AccountBookTransactionType type,
        String title, String storeName, String category,
        @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal amount, LocalDate transactionDate, String memo,
        LocalDateTime createdAt, AccountBookTransactionSourceType sourceType, Long sourceId, Integer sourceYear,
        Integer sourceMonth, @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal originalAmount,
        String originalCurrencyCode, @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal exchangeRate,
        LocalDate requestedRateDate, LocalDate effectiveRateDate, String exchangeRateProvider,
        String targetCurrencyCode, Instant rateFetchedAt, Instant convertedAt, Integer roundingPrecision,
        String roundingMode, String conversionPolicyVersion, String conversionQuoteId,
        @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal purchaseTotal,
        @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal bookAmount, String receiptPaymentBreakdownJson,
        @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal cashTendered,
        @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal changeAmount, String amountPolicyVersion,
        String amountReason, String amountReviewStatus, String receiptBranchName, String receiptSourceImageId,
        Integer receiptAnalysisRevision, String receiptTransactionTime) {
    /**
     * 저장된 거래를 외부 응답으로 옮긴다. 입력된 금액, 통화 환산 근거 및 영수증 정보를 기존 순서로 보존한다.
     */
    public static AccountBookTransactionResponseDto from(AccountBookTransaction transaction) {
        return new AccountBookTransactionResponseDto(transaction.getId(), transaction.getAccountBook().getId(),
                transaction.getType(), transaction.getTitle(), transaction.getStoreName(), transaction.getCategory(),
                transaction.getAmount(), transaction.getTransactionDate(), transaction.getMemo(),
                transaction.getCreatedAt(), transaction.getSourceType(), transaction.getSourceId(),

                // 기본 거래 다음에는 저장된 원본 통화와 환율·환산 시점을 순서대로 매핑한다.
                transaction.getSourceYear(), transaction.getSourceMonth(), transaction.getOriginalAmount(),
                transaction.getOriginalCurrencyCode(), transaction.getExchangeRate(),
                transaction.getRequestedRateDate(), transaction.getEffectiveRateDate(),
                transaction.getExchangeRateProvider(), transaction.getTargetCurrencyCode(),
                transaction.getRateFetchedAt(), transaction.getConvertedAt(), transaction.getRoundingPrecision(),
                transaction.getRoundingMode(), transaction.getConversionPolicyVersion(),

                // 환산 견적 이후 영수증의 결제 및 검토 근거를 옮긴다. 응답을 만들면서 금액을 다시 계산하지 않는다.
                transaction.getConversionQuoteId(), transaction.getPurchaseTotal(), transaction.getBookAmount(),
                transaction.getReceiptPaymentBreakdownJson(), transaction.getCashTendered(),
                transaction.getChangeAmount(), transaction.getAmountPolicyVersion(), transaction.getAmountReason(),
                transaction.getAmountReviewStatus(), transaction.getReceiptBranchName(),
                transaction.getReceiptSourceImageId(), transaction.getReceiptAnalysisRevision(),
                transaction.getReceiptTransactionTime());
    }
}
