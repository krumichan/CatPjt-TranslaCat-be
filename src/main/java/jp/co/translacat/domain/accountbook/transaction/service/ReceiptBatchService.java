package jp.co.translacat.domain.accountbook.transaction.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.transaction.dto.AccountBookTransactionResponseDto;
import jp.co.translacat.domain.accountbook.transaction.dto.ReceiptBatchRequestDto;
import jp.co.translacat.domain.accountbook.transaction.dto.ReceiptConversionRequestDto;
import jp.co.translacat.domain.accountbook.transaction.dto.ReceiptConversionResponseDto;
import jp.co.translacat.domain.accountbook.transaction.exception.ReceiptRegistrationException;
import jp.co.translacat.domain.accountbook.transaction.repository.ReceiptBatchRegistrationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class ReceiptBatchService {
    private final AccountBookAccessService access;
    private final ReceiptConversionService conversions;
    private final ReceiptBatchRegistrationExecutor executor;
    private final ReceiptBatchRegistrationRepository registrations;
    private final ReceiptBatchFingerprint fingerprint;
    private final ObjectMapper objectMapper;
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{8,100}");

    /**
     * 가계부 멤버가 확인한 결제 정보에서 장부 금액을 다시 결정하고 해당 금액의 새 환산 견적을 반환한다.
     */
    public ReceiptConversionResponseDto recalculate(Long bookId, Long userId, ReceiptConversionRequestDto request) {
        var book = access.getAccessibleAccountBook(bookId, userId);

        // 접근한 가계부의 금액을 정산한 뒤 통화·거래일과 계산 지문으로 환산 정책을 적용한다.
        var amountDecision = ReceiptAmountPolicy.decide(
                request.purchaseTotal() != null ? request.purchaseTotal() : request.originalAmount(),
                request.paymentBreakdown(), request.cashTendered(), request.change());
        return conversions.convert(amountDecision.ready() ? amountDecision.bookAmount() : null,
                request.originalCurrencyCode(), request.transactionDate(), book.getCurrency(), bookId,
                amountDecision.fingerprint());
    }

    /**
     * 멱등 키로 검토를 마친 영수증 묶음을 등록하고 저장된 거래 목록을 반환한다.
     * 이미 처리된 동일 키와 지문에는 기록된 응답을 돌려준다. 키만 같고 본문이 다르면 충돌을 반환한다.
     */
    public List<AccountBookTransactionResponseDto> register(
            Long bookId, Long userId, String idempotencyKey, ReceiptBatchRequestDto request) {
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw ReceiptRegistrationException.invalidKey();
        }
        // 키의 입력 형식을 검사한 다음 내용 지문을 계산해 DB 등록을 시도한다.
        String payloadFingerprint = fingerprint.create(request);
        try {
            return executor.execute(bookId, userId, idempotencyKey, payloadFingerprint, request);
        } catch (DataIntegrityViolationException duplicate) {
            // 동시 등록에서 충돌한 경우 같은 가계부·사용자·키의 완료 기록인지 확인한다. 관계없는 제약 실패는 전달한다.
            var existing = registrations.findByAccountBookIdAndUserIdAndIdempotencyKey(bookId, userId, idempotencyKey)
                                   .orElseThrow(() -> duplicate);
            if (!payloadFingerprint.equals(existing.getPayloadFingerprint())) {
                throw ReceiptRegistrationException.idempotencyConflict();
            }
            if (existing.getResponseJson() == null) {
                throw new IllegalStateException("The idempotent receipt result is incomplete.");
            }
            // 현재 입력과 지문이 같고 이전 응답이 저장된 경우에만 그 결과를 복원한다.
            try {
                return objectMapper.readValue(
                        existing.getResponseJson(), new TypeReference<List<AccountBookTransactionResponseDto>>() {});
            } catch (IOException e) {
                throw new IllegalStateException("Failed to restore the receipt batch response.", e);
            }
        }
    }
}
