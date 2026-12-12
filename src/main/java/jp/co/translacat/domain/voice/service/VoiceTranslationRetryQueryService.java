package jp.co.translacat.domain.voice.service;

import jp.co.translacat.domain.voice.entity.VoiceSegment;
import jp.co.translacat.domain.voice.enums.VoiceProcessingMode;
import jp.co.translacat.domain.voice.enums.VoiceSegmentStatus;
import jp.co.translacat.domain.voice.enums.VoiceSourceLanguageMode;
import jp.co.translacat.domain.voice.model.VoiceTranslationRetryContext;
import jp.co.translacat.domain.voice.repository.VoiceSegmentRepository;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.domain.voice.support.VoicePolicy;
import jp.co.translacat.global.exception.BusinessException;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class VoiceTranslationRetryQueryService {

    private static final Set<String> NON_RETRYABLE_LANGUAGE_ERRORS = Set.of(
            VoiceErrorCode.AI_LANGUAGE_UNDETERMINED,
            VoiceErrorCode.AI_UNSUPPORTED_LANGUAGE,
            VoiceErrorCode.AI_LANGUAGE_MISMATCH
    );

    private final VoiceSegmentRepository segmentRepository;

    /**
     * 요청자의 발화에서 번역 재시도에 필요한 원문과 언어를 가져온다.
     *
     * @param userId 세션 소유자 ID
     * @param sessionId 발화가 속한 세션 ID
     * @param segmentId 번역할 발화 ID
     * @return 원문과 확정한 원본·대상 언어
     * @throws BusinessException 발화가 없거나 재시도 조건을 충족하지 않는 경우
     */
    public VoiceTranslationRetryContext prepare(
            Long userId,
            String sessionId,
            Long segmentId
    ) {
        // 요청자 소유의 세션과 발화가 함께 일치할 때만 가져온다.
        VoiceSegment segment = segmentRepository
                .findByIdAndSession_IdAndSession_User_Id(
                        segmentId,
                        sessionId,
                        userId
                )
                .orElseThrow(this::notFound);

        // ローカル処理のセッションからクラウド翻訳の再試行を呼び出さない。
        var session = segment.getSession();
        var processingMode = VoiceProcessingMode.fromSnapshot(session.getPolicySnapshot());
        if (processingMode == VoiceProcessingMode.FREE) {
            throw new BusinessException("Cloud translation retry is unavailable in free mode.",
                    VoiceErrorCode.FREE_ACTION_UNAVAILABLE);
        }

        // 언어 필터가 거절한 원문은 텍스트 번역 재시도로 우회하지 않는다.
        if (segment.getStatus() != VoiceSegmentStatus.TRANSLATION_FAILED
                || (segment.getErrorCode() != null
                && NON_RETRYABLE_LANGUAGE_ERRORS.contains(segment.getErrorCode()))) {
            throw new BusinessException(
                    "Only retryable translation-failed segments can be retried.",
                    VoiceErrorCode.RETRY_NOT_ALLOWED
            );
        }
        if (segment.getSourceText() == null
                || segment.getSourceText().isBlank()) {
            throw new BusinessException(
                    "Voice source transcript is unavailable.",
                    VoiceErrorCode.RETRY_SOURCE_UNAVAILABLE
            );
        }

        // 自動検出で混用された原文は、再翻訳でも単一言語に固定しない。
        if (processingMode != null && session.getSourceLanguageMode() == VoiceSourceLanguageMode.AUTO) {
            return new VoiceTranslationRetryContext(segment.getSourceText(), "auto", segment.getTargetLanguage());
        }

        // AUTO 전환 초기에는 대표 언어 lock이 과거 발화를 가리킬 수 있다.
        // 운영 STT의 신뢰된 감지는 수치 신뢰도 없이 도착하지만, 그 신뢰 여부 자체는 DB에 저장되지 않는다.
        String detectedLanguage = normalizeLanguage(segment.getDetectedLanguage());
        String observedLanguage = segment.getDetectedLanguage();
        if (observedLanguage != null && !observedLanguage.isBlank()
                && !"und".equalsIgnoreCase(observedLanguage.trim()) && detectedLanguage == null) {
            throw new BusinessException(
                    "Detected Voice language is unsupported.",
                    VoiceErrorCode.RETRY_LANGUAGE_UNAVAILABLE
            );
        }

        Double confidence = segment.getLanguageConfidence();
        String lockedLanguage = normalizeLanguage(segment.getLockedLanguage());
        String sourceLanguage;
        if (detectedLanguage != null && confidence != null
                && Double.isFinite(confidence) && confidence >= 0.5) {
            sourceLanguage = detectedLanguage;
        } else if (detectedLanguage != null && confidence == null) {
            // 번역 단계까지 간 발화에서 잠금이 없거나 같은 경우에는 감지 언어를 재사용할 수 있다.
            // 다른 과거 잠금이 있으면 AI가 어느 쪽을 택했는지 알 수 없으므로 추측해 재시도하지 않는다.
            if (lockedLanguage != null && !lockedLanguage.equals(detectedLanguage)) {
                throw new BusinessException(
                        "Voice source language cannot be resolved safely for retry.",
                        VoiceErrorCode.RETRY_LANGUAGE_UNAVAILABLE
                );
            }

            sourceLanguage = detectedLanguage;
        } else {
            sourceLanguage = lockedLanguage;
        }
        if (sourceLanguage == null) {
            throw new BusinessException(
                    "Voice source language is unavailable.",
                    VoiceErrorCode.RETRY_LANGUAGE_UNAVAILABLE
            );
        }

        // 저장된 원문과 판정에 사용한 언어로 텍스트 번역 문맥을 구성한다.
        return new VoiceTranslationRetryContext(
                segment.getSourceText(),
                sourceLanguage,
                segment.getTargetLanguage()
        );
    }

    // 지역이 붙은 값은 지원 기본 언어로 정규화한다. 누락·공백·지원 집합 밖인 값은 재시도 언어로 사용할 수 없어 null이다.
    private String normalizeLanguage(String language) {
        if (language == null || language.isBlank()) {
            return null;
        }

        String normalized = language.trim().toLowerCase(Locale.ROOT).split("-", 2)[0];
        return VoicePolicy.SUPPORTED_LANGUAGES.contains(normalized) ? normalized : null;
    }

    // 존재하지 않거나 요청자의 소유가 아닌 발화에 동일한 오류를 사용한다.
    private BusinessException notFound() {
        return new BusinessException(
                "Voice segment was not found.",
                VoiceErrorCode.NOT_FOUND
        );
    }
}
