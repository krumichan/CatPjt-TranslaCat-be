package jp.co.translacat.domain.accountbook.transaction.service;

import jp.co.translacat.domain.accountbook.transaction.dto.ReceiptPaymentItemDto;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Server-authoritative interpretation of receipt totals and payment allocations.
 */
public final class ReceiptAmountPolicy {
    public static final String VERSION = "receipt-book-amount-v1";
    private static final Set<String> PAID_TYPES =
            Set.of("CASH", "CREDIT_CARD", "DEBIT_CARD", "ELECTRONIC_MONEY", "GIFT_CARD", "VOUCHER", "OTHER_PAID");

    private ReceiptAmountPolicy() {
    }

    public record Decision(BigDecimal purchaseTotal, BigDecimal bookAmount, List<ReceiptPaymentItemDto> payments,
            BigDecimal cashTendered, BigDecimal change, String status, String reason, String policyVersion,
            String fingerprint, List<String> warnings) {
        public boolean ready() {
            return "READY".equals(status);
        }
    }

    private record PaymentKey(String type, BigDecimal amount) {}

    /**
     * 구매총액과 결제 상세에서 장부에 반영할 실제 지급액을 계산한다.
     * 검증 실패는 재검토로, 전액 포인트 결제는 제외로 표시한다. 결과는 계산 근거 지문과 경고를 포함한다.
     */
    public static Decision decide(BigDecimal purchaseTotal, List<ReceiptPaymentItemDto> payments,
            BigDecimal cashTendered, BigDecimal change) {
        // 유효한 구매총액과 현금 원자료를 확보한 뒤 결제 배분 여부에 따라 계산 경로를 고른다.
        List<String> warnings = new ArrayList<>();
        List<ReceiptPaymentItemDto> source = payments == null ? List.of() : payments;
        if (!validPositive(purchaseTotal))
            return decision(purchaseTotal, null, source, cashTendered, change, "NEEDS_REVIEW",
                    "MISSING_OR_INVALID_PURCHASE_TOTAL", warnings);
        if (!validOptional(cashTendered) || !validOptional(change))
            return decision(purchaseTotal, null, source, cashTendered, change, "NEEDS_REVIEW", "INVALID_CASH_FACTS",
                    List.of("INVALID_CASH_FACTS"));
        if (source.isEmpty()) {
            warnings.add("PURCHASE_TOTAL_WITHOUT_ALLOCATION");
            return decision(purchaseTotal, purchaseTotal, source, cashTendered, change, "READY",
                    "PURCHASE_TOTAL_NO_PAYMENT_ALLOCATION", warnings);
        }

        // 명시적으로 같은 증빙에서 온 결제만 먼저 정리한다. 같은 그룹에 서로 다른 값이 있으면 재검토한다.
        Map<String, ReceiptPaymentItemDto> groups = new LinkedHashMap<>();
        List<ReceiptPaymentItemDto> collapsed = new ArrayList<>();
        for (ReceiptPaymentItemDto payment : source) {
            if (payment == null || !validPositive(payment.amount()) || payment.paymentType() == null
                    || !(PAID_TYPES.contains(payment.paymentType())
                            || "LOYALTY_POINTS".equals(payment.paymentType()))) {
                return decision(purchaseTotal, null, source, cashTendered, change, "NEEDS_REVIEW",
                        "INVALID_PAYMENT_ALLOCATION", List.of("INVALID_PAYMENT_ALLOCATION"));
            }
            String group = trimToNull(payment.duplicateGroup());
            if (group == null) {
                collapsed.add(payment);
                continue;
            }
            ReceiptPaymentItemDto previous = groups.putIfAbsent(group, payment);
            if (previous == null)
                collapsed.add(payment);
            else if (!previous.paymentType().equals(payment.paymentType())
                    || previous.amount().compareTo(payment.amount()) != 0)
                return decision(purchaseTotal, null, source, cashTendered, change, "NEEDS_REVIEW",
                        "PAYMENT_DUPLICATE_CONFLICT", List.of("CONFLICTING_DUPLICATE_PAYMENT_GROUP"));
        }
        if (collapsed.size() < source.size())
            warnings.add("DUPLICATE_PAYMENT_DETAIL_COLLAPSED");

        // 포인트와 실제 결제액을 나눠 합산하고, 건넨 현금에서 거스름돈을 뺀 값으로 현금 지급액을 맞춘다.
        BigDecimal points = sum(collapsed, Set.of("LOYALTY_POINTS"));
        List<ReceiptPaymentItemDto> cashItems = collapsed.stream().filter(p -> "CASH".equals(p.paymentType())).toList();
        BigDecimal cashPaid =
                cashItems.stream().map(ReceiptPaymentItemDto::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal nonCashPaid =
                collapsed.stream()
                        .filter(p -> PAID_TYPES.contains(p.paymentType()) && !"CASH".equals(p.paymentType()))
                        .map(ReceiptPaymentItemDto::amount)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (cashTendered != null) {
            if (change == null || cashTendered.compareTo(change) < 0)
                return decision(purchaseTotal, null, source, cashTendered, change, "NEEDS_REVIEW", "INVALID_CASH_FACTS",
                        List.of("INVALID_CASH_FACTS"));
            BigDecimal netCash = cashTendered.subtract(change);
            if (!cashItems.isEmpty()
                    && cashPaid.compareTo(cashTendered) != 0
                    && cashPaid.compareTo(netCash) != 0)
                return decision(purchaseTotal, null, source, cashTendered, change, "NEEDS_REVIEW", "INVALID_CASH_FACTS",
                        List.of("CASH_ALLOCATION_DISAGREES"));
            if (!cashItems.isEmpty() && cashPaid.compareTo(cashTendered) == 0 && cashPaid.compareTo(netCash) != 0)
                warnings.add("CASH_TENDERED_NOT_DOUBLE_COUNTED");
            cashPaid = netCash;
        } else if (cashItems.isEmpty() && change != null && change.signum() != 0) {
            return decision(purchaseTotal, null, source, cashTendered, change, "NEEDS_REVIEW", "INVALID_CASH_FACTS",
                    List.of("INVALID_CASH_FACTS"));
        }
        BigDecimal paid = nonCashPaid.add(cashPaid);

        // 합계가 다를 때만 중복 후보와 총액을 반복한 결제 행을 확인한다. 구매총액과 대조되는 경우에만 보정한다.
        if (points.add(paid).compareTo(purchaseTotal) != 0) {
            LinkedHashSet<PaymentKey> unique = new LinkedHashSet<>();
            int ungroupedCount = 0;
            BigDecimal fixedPaid = cashPaid;
            for (ReceiptPaymentItemDto payment : collapsed) {
                if (!PAID_TYPES.contains(payment.paymentType()))
                    continue;
                if (payment.duplicateGroup() == null && !"CASH".equals(payment.paymentType())) {
                    ungroupedCount++;
                    unique.add(new PaymentKey(payment.paymentType(), payment.amount()));
                } else if (!"CASH".equals(payment.paymentType()))
                    fixedPaid = fixedPaid.add(payment.amount());
            }
            BigDecimal deduplicated = fixedPaid;
            for (PaymentKey key : unique)
                deduplicated = deduplicated.add(key.amount());
            if (unique.size() < ungroupedCount && points.add(deduplicated).compareTo(purchaseTotal) == 0) {
                paid = deduplicated;
                warnings.add("DUPLICATE_PAYMENT_DETAIL_COLLAPSED");
            } else if (points.signum() > 0
                    && points.compareTo(purchaseTotal) < 0
                    && cashPaid.signum() == 0
                    && nonCashPaid.compareTo(purchaseTotal) == 0) {
                paid = purchaseTotal.subtract(points);
                warnings.add("GROSS_PAYMENT_LINE_REPLACED_BY_NET_SETTLEMENT");
            } else
                return decision(purchaseTotal, null, source, cashTendered, change, "NEEDS_REVIEW",
                        "PAYMENT_TOTAL_MISMATCH", List.of("PAYMENT_TOTAL_MISMATCH"));
        }

        // 계산을 마친 뒤 전액 포인트를 먼저 분리해야 실제 지급액 오류와 구별할 수 있다.
        if (paid.signum() == 0 && points.compareTo(purchaseTotal) == 0)
            return decision(purchaseTotal, BigDecimal.ZERO, source, cashTendered, change, "EXCLUDED",
                    "FULL_LOYALTY_REDEMPTION", List.of("ZERO_BOOK_AMOUNT_EXCLUDED"));
        if (paid.signum() <= 0)
            return decision(purchaseTotal, null, source, cashTendered, change, "NEEDS_REVIEW", "INVALID_BOOK_AMOUNT",
                    List.of("INVALID_BOOK_AMOUNT"));
        return decision(purchaseTotal, paid, source, cashTendered, change, "READY",
                "SETTLED_PAYMENT_EXCLUDING_LOYALTY_POINTS", warnings);
    }

    private static BigDecimal sum(List<ReceiptPaymentItemDto> values, Set<String> types) {
        return values.stream()
                .filter(p -> types.contains(p.paymentType()))
                .map(ReceiptPaymentItemDto::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static boolean validPositive(BigDecimal value) {
        return value != null && value.signum() > 0 && value.scale() <= 8
                && (long) value.precision() - value.scale() <= 20;
    }

    private static boolean validOptional(BigDecimal value) {
        return value == null
                || (value.signum() >= 0 && value.scale() <= 8 && (long) value.precision() - value.scale() <= 20);
    }

    private static String trimToNull(String value) {
        if (value == null || value.trim().isEmpty())
            return null;
        return value.trim();
    }

    // 동일한 결제 근거와 상태를 환율 조회에서 대조할 수 있게 계산 지문을 붙인다.
    private static Decision decision(BigDecimal purchaseTotal, BigDecimal bookAmount,
            List<ReceiptPaymentItemDto> payments, BigDecimal cashTendered, BigDecimal change, String status,
            String reason, List<String> warnings) {
        String canonical = decimal(purchaseTotal) + '|' + decimal(bookAmount) + '|' + decimal(cashTendered) + '|'
                + decimal(change) + '|' + status + '|' + reason + '|'
                + payments.stream()
                          .map(p
                                  -> p == null ? "-"
                                               : p.paymentType() + ':' + decimal(p.amount()) + ':'
                                                  + Objects.toString(p.duplicateGroup(), "-"))
                          .reduce("", (a, b) -> a + ';' + b);
        return new Decision(purchaseTotal, bookAmount, payments.stream().filter(Objects::nonNull).toList(),
                cashTendered, change, status, reason, VERSION, sha256(canonical), List.copyOf(warnings));
    }

    private static String decimal(BigDecimal value) {
        return value == null ? "-" : value.stripTrailingZeros().toPlainString();
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable.", impossible);
        }
    }
}
