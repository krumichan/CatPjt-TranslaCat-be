package jp.co.translacat.domain.accountbook.transaction.dto;

public record AccountBookTransactionMonthResponseDto(
        String value, String label, Integer year, Integer month, Boolean currentMonth) {
    /**
     * 연·월로 조회 키와 표시 라벨을 만든다. 현재 월 표시 여부는 호출자가 제공한다.
     */
    public static AccountBookTransactionMonthResponseDto of(Integer year, Integer month, Boolean currentMonth) {
        String value = "%04d-%02d".formatted(year, month);
        String label = "%04d.%02d".formatted(year, month);

        return new AccountBookTransactionMonthResponseDto(value, label, year, month, currentMonth);
    }
}