package jp.co.translacat.domain.accountbook.fixedcost.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import jp.co.translacat.domain.accountbook.common.serialization.DecimalStringSerializer;
import jp.co.translacat.domain.accountbook.fixedcost.entity.AccountBookFixedCost;

import java.math.BigDecimal;

public record AccountBookFixedCostResponseDto(Long id, Long accountBookId, String title, String storeName,
        String category, @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal amount, Integer paymentDay,
        Integer startYear, Integer startMonth, Integer endYear, Integer endMonth, Integer lastGeneratedYear,
        Integer lastGeneratedMonth, String memo, Boolean active) {
    /**
     * 저장된 고정비에서 금액·결제일·기간·최근 생성 월을 외부 DTO로 변환한다.
     * 종료 월이나 최근 생성 월이 없으면 각 연·월 필드에 null을 전달한다.
     */
    public static AccountBookFixedCostResponseDto from(AccountBookFixedCost fixedCost) {
        return new AccountBookFixedCostResponseDto(fixedCost.getId(), fixedCost.getAccountBook().getId(),
                fixedCost.getTitle(), fixedCost.getStoreName(), fixedCost.getCategory(), fixedCost.getAmount(),
                fixedCost.getPaymentDay(), fixedCost.getStartMonth().getYear(),
                fixedCost.getStartMonth().getMonthValue(),

                // 기간의 시작은 필수 값이다. 종료와 최근 생성 월은 각각 존재할 때만 연·월로 나눈다.
                fixedCost.getEndMonth() == null ? null : fixedCost.getEndMonth().getYear(),
                fixedCost.getEndMonth() == null ? null : fixedCost.getEndMonth().getMonthValue(),
                fixedCost.getLastGeneratedMonth() == null ? null : fixedCost.getLastGeneratedMonth().getYear(),
                fixedCost.getLastGeneratedMonth() == null ? null : fixedCost.getLastGeneratedMonth().getMonthValue(),
                fixedCost.getMemo(), fixedCost.getActive());
    }
}
