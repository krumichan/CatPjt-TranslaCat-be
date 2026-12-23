package jp.co.translacat.domain.accountbook.transaction.facade;

import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.receiptkeyword.service.ReceiptAnalysisOptionQueryService;
import jp.co.translacat.domain.accountbook.receiptkeyword.service.ReceiptCategorySuggestionPolicy;
import jp.co.translacat.domain.accountbook.transaction.dto.ReceiptAnalysisResponseDto;
import jp.co.translacat.domain.accountbook.transaction.dto.ReceiptPaymentItemDto;
import jp.co.translacat.domain.accountbook.transaction.dto.ReceiptRuntimeIdentityResponseDto;
import jp.co.translacat.domain.accountbook.transaction.enums.ReceiptAnalysisMode;
import jp.co.translacat.domain.accountbook.transaction.service.ReceiptAmountPolicy;
import jp.co.translacat.domain.accountbook.transaction.service.ReceiptConversionService;
import jp.co.translacat.domain.currency.entity.Currency;
import jp.co.translacat.infrastructure.client.ai.server.AiServerClient;
import jp.co.translacat.infrastructure.client.ai.server.dto.AiReceiptAnalysisResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;

@Component
@RequiredArgsConstructor
@Slf4j
public class AccountBookReceiptAnalysisFacade {
    private final AccountBookAccessService accountBookAccessService;
    private final ReceiptAnalysisOptionQueryService receiptAnalysisOptionQueryService;
    private final AiServerClient aiServerClient;
    private final ReceiptConversionService conversions;

    /**
     * 가계부 접근과 분석 모드를 확인한 뒤 업로드 영수증의 검토용 분석 결과를 최대 30개 반환한다.
     * OCR·카테고리·금액과 환산 경고를 반환한다. 거래 저장은 별도 등록 호출이 담당한다.
     */
    public ReceiptAnalysisResponseDto analyze(Long bookId, Long userId, MultipartFile file, String mode) {
        long started = System.nanoTime();
        // 가계부 멤버와 설정을 먼저 확인하고 분석 옵션을 확정한 뒤 업로드를 AI에 전달한다.
        var book = accountBookAccessService.getAccessibleAccountBook(bookId, userId);
        var options = receiptAnalysisOptionQueryService.getOptions(bookId).withAnalysisMode(
                ReceiptAnalysisMode.fromNullable(mode).name());
        boolean categoryCandidatesDelivered = options.categoryCandidates() != null;
        List<String> categoryCandidates = categoryCandidatesDelivered ? options.categoryCandidates() : List.of();
        var response = aiServerClient.callReceiptAnalysis(file, options);
        if (response == null)
            throw new IllegalArgumentException("Receipt analysis returned no response.");
        // 공급자 결과의 개수를 제한하고 누락·중복 ID를 교체해 화면에서 각 영수증을 독립적으로 검토할 수 있게 한다.
        List<ReceiptAnalysisResponseDto.Item> results = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (var item : response.receipts() == null ? List.<AiReceiptAnalysisResponse.Item>of() : response.receipts()) {
            if (results.size() == 30)
                break;
            String id = item == null ? null : item.receiptId();
            if (id == null || id.isBlank() || id.length() > 100 || !ids.add(id)) {
                id = "receipt-" + (results.size() + 1) + "-" + UUID.randomUUID();
                ids.add(id);
            }
            results.add(
                    map(item, id, book.getCurrency(), categoryCandidates, options.defaultCategoryCandidates(), bookId));
        }

        // 각 항목에서 금액·통화·분류 검토를 마친 뒤 등록 가능 건수와 경고를 집계한다.
        long ready = results.stream()
                             .filter(i
                                     -> "READY".equals(i.status())
                                             && ("CONVERTED".equals(i.conversionStatus())
                                                     || "NOT_REQUIRED".equals(i.conversionStatus())))
                             .count();
        log.info("receipt_analysis accountBookId={} mode={} count={} ready={} review={}"
                        + " latencyMs={}",
                bookId, options.analysisMode(), results.size(), ready, results.size() - ready,
                (System.nanoTime() - started) / 1_000_000);
        List<String> topWarnings = new ArrayList<>(safe(response.warnings()));
        if (!categoryCandidatesDelivered)
            topWarnings.add("CATEGORY_CANDIDATES_NOT_DELIVERED");
        else if (categoryCandidates.isEmpty())
            topWarnings.add("CATEGORY_CANDIDATES_EMPTY");
        if (response.receipts() != null && response.receipts().size() > 30)
            topWarnings.add("RECEIPT_LIMIT_REACHED");

        // 가계부 기존 분류를 먼저 표시하고 이름이 겹치지 않는 기본 분류만 뒤에 덧붙인다.
        List<ReceiptAnalysisResponseDto.CategoryOption> categoryOptions = new ArrayList<>();
        categoryCandidates.forEach(
                name -> categoryOptions.add(new ReceiptAnalysisResponseDto.CategoryOption(name, "EXISTING")));
        options.defaultCategoryCandidates()
                .stream()
                .filter(name -> categoryCandidates.stream().noneMatch(name::equalsIgnoreCase))
                .forEach(name -> categoryOptions.add(new ReceiptAnalysisResponseDto.CategoryOption(name, "DEFAULT")));
        return new ReceiptAnalysisResponseDto(results, results.size(), topWarnings, response.ocrEngine(),
                response.usedAi(), categoryOptions, response.analysisTraceId(),
                ReceiptRuntimeIdentityResponseDto.from(response.runtimeIdentity()));
    }

    public ReceiptRuntimeIdentityResponseDto runtimeIdentity(Long bookId, Long userId) {
        accountBookAccessService.getAccessibleAccountBook(bookId, userId);
        return ReceiptRuntimeIdentityResponseDto.from(aiServerClient.callReceiptRuntimeIdentity());
    }

    // 공급자의 영수증 한 건을 파싱하고 장부 금액을 결정한 뒤 환산·분류·검토 상태를 반환한다. 해석 실패는 항목 경고로 기록한다.
    private ReceiptAnalysisResponseDto.Item map(AiReceiptAnalysisResponse.Item item, String id, Currency target,
            List<String> categories, List<String> defaultCategories, Long bookId) {
        if (item == null)
            item = new AiReceiptAnalysisResponse.Item(
                    id, null, null, null, null, null, null, null, null, null, "UNREADABLE", List.of("UNREADABLE"));
        List<String> warnings = new ArrayList<>(safe(item.warnings()));

        // 결제 내역을 결정하기 전에 합계·받은 현금·거스름돈과 결제별 금액을 파싱한다.
        BigDecimal purchaseTotal =
                parseMoney(item.purchaseTotal() != null ? item.purchaseTotal() : item.originalAmount(), false, warnings,
                        "INVALID_AMOUNT");
        BigDecimal cashTendered = parseMoney(item.cashTendered(), true, warnings, "INVALID_CASH_TENDERED");
        BigDecimal change = parseMoney(item.change(), true, warnings, "INVALID_CHANGE");
        List<ReceiptPaymentItemDto> payments = new ArrayList<>();
        for (var payment : item.paymentBreakdown() == null ? List.<AiReceiptAnalysisResponse.PaymentItem>of()
                                                           : item.paymentBreakdown()) {
            BigDecimal paymentAmount =
                    payment == null ? null : parseMoney(payment.amount(), false, warnings, "INVALID_PAYMENT_AMOUNT");
            payments.add(payment == null ? null
                                         : new ReceiptPaymentItemDto(payment.paymentType(), paymentAmount,
                                                   payment.evidence(), payment.duplicateGroup()));
        }

        // 금액 정책으로 장부 입력을 다시 결정한다. AI 제시 금액과 다르면 기존 경고로 이력을 남긴다.
        var amountDecision = ReceiptAmountPolicy.decide(purchaseTotal, payments, cashTendered, change);
        warnings.addAll(amountDecision.warnings());
        BigDecimal amount = amountDecision.ready() ? amountDecision.bookAmount() : null;
        BigDecimal aiBookAmount = parseMoney(item.bookAmount(), true, warnings, "INVALID_AI_BOOK_AMOUNT");
        if (aiBookAmount != null && amountDecision.bookAmount() != null
                && aiBookAmount.compareTo(amountDecision.bookAmount()) != 0)
            warnings.add("AI_BOOK_AMOUNT_DISAGREED");

        // 거래 날짜와 시각을 각각 읽어 날짜가 잘못된 경우 환율 조회 단계에서 검토할 수 있게 한다.
        LocalDate date = null;
        try {
            if (item.transactionDate() != null)
                date = LocalDate.parse(item.transactionDate());
        } catch (java.time.DateTimeException e) {
            warnings.add("INVALID_DATE");
        }
        String transactionTime = null;
        try {
            if (item.transactionTime() != null)
                transactionTime = LocalTime.parse(item.transactionTime()).toString();
        } catch (java.time.DateTimeException e) {
            warnings.add("INVALID_TIME");
        }

        // 금액 정책 결과, 날짜와 통화로 견적을 구한 다음 실제 선택 가능한 분류와 신뢰도를 확인한다.
        var conversion = conversions.convert(
                amount, item.detectedCurrencyCode(), date, target, bookId, amountDecision.fingerprint());
        warnings.addAll(conversion.warnings());
        var category = ReceiptCategorySuggestionPolicy.resolve(
                item.categoryName(), item.categoryReason(), categories, defaultCategories);
        warnings.addAll(category.warnings());
        Double confidence = item.confidence();
        if (confidence != null && (!Double.isFinite(confidence) || confidence < 0 || confidence > 1)) {
            confidence = null;
            warnings.add("INVALID_CONFIDENCE");
        }

        // 금액·환산·분류 검사가 모두 끝난 뒤 이전 OCR 상태와 함께 최종 등록 가능 여부를 판정한다.
        String status = "UNREADABLE".equals(item.status()) ? "UNREADABLE"
                : ("READY".equals(item.status()) && conversion.registrable() && amountDecision.ready()
                          && category.name() != null && item.title() != null && !item.title().isBlank())
                ? "READY"
                : "NEEDS_REVIEW";
        return new ReceiptAnalysisResponseDto.Item(id, item.title(), item.storeName(), item.branchName(),
                item.merchantEvidence(), item.branchEvidence(), item.boundingBox(), item.identitySourceBox(),
                item.identityVerification(), item.financialSourceBox(), item.financialRecoveryProvenance(),
                amountDecision.purchaseTotal(), amountDecision.payments(), amountDecision.cashTendered(),
                amountDecision.change(), amountDecision.bookAmount(), amountDecision.policyVersion(),
                amountDecision.reason(), amountDecision.status(), amountDecision.bookAmount(),
                conversion.originalCurrencyCode(), date, transactionTime, category.name(), category.source(),
                category.reason(), item.memo(), confidence, item.detectedLanguage(), status,
                warnings.stream().distinct().toList(), conversion.originalCurrencyCode(), target.getCode(),
                conversion.convertedAmount(), conversion.exchangeRate(), conversion.requestedRateDate(),
                conversion.effectiveRateDate(), conversion.exchangeRateProvider(), conversion.rateFetchedAt(),
                conversion.convertedAt(), conversion.roundingPrecision(), conversion.roundingMode(),
                conversion.conversionPolicyVersion(), conversion.conversionQuoteId(), conversion.conversionStatus(),
                conversion.rateDateFallback());
    }

    // OCR 금액 문자열을 허용된 범위의 소수로 변환한다. 값이 없는 경우 null이며 잘못된 값은 경고를 추가한다.
    private BigDecimal parseMoney(String raw, boolean allowZero, List<String> warnings, String warning) {
        if (raw == null)
            return null;
        BigDecimal value;
        try {
            if (raw.length() >= 100)
                throw new NumberFormatException("too long");
            value = new BigDecimal(raw);
        } catch (NumberFormatException e) {
            warnings.add(warning);
            return null;
        }

        // 문자열 파싱 후 음수·0 허용 여부와 정수부·소수부 크기를 검사해 거래 저장 범위에 맞춘다.
        if ((allowZero ? value.signum() < 0 : value.signum() <= 0)
                || value.stripTrailingZeros().scale() > 8
                || (long) value.precision() - value.scale() > 20) {
            warnings.add(warning);
            return null;
        }
        return value;
    }

    private List<String> safe(List<String> values) {
        return values == null ? List.of() : values.stream().filter(Objects::nonNull).toList();
    }
}
