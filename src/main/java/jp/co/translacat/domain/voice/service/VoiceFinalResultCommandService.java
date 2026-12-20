package jp.co.translacat.domain.voice.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.voice.entity.VoiceSegment;
import jp.co.translacat.domain.voice.entity.VoiceSession;
import jp.co.translacat.domain.voice.entity.VoiceUsageLedger;
import jp.co.translacat.domain.voice.enums.VoiceSegmentStatus;
import jp.co.translacat.domain.voice.model.VoiceStreamContext;
import jp.co.translacat.domain.voice.repository.VoiceSegmentRepository;
import jp.co.translacat.domain.voice.repository.VoiceSessionRepository;
import jp.co.translacat.domain.voice.repository.VoiceUsageLedgerRepository;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.global.exception.BusinessException;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;

/**
 * 최종 음성 이벤트의 원문·번역·읽기와 사용량을 세션 잠금 아래 저장한다.
 */
@Service
@RequiredArgsConstructor
public class VoiceFinalResultCommandService {
    private final VoiceSessionRepository sessionRepository;
    private final VoiceSegmentRepository segmentRepository;
    private final VoiceUsageLedgerRepository usageRepository;
    private final VoiceStreamCommandService streamCommandService;
    private final ObjectMapper objectMapper;
    private final VoiceSourceReadingService sourceReadingService;

    /**
     * 확정 원문 이벤트를 세션·채널·순번에 귀속하고 저장된 세그먼트를 반환한다.
     * 같은 이벤트는 저장 결과를 재사용한다. 중복 ID의 원문이나 이미 차지한 순번이 다르면 비즈니스 예외를 전달한다.
     */
    @Transactional
    public VoiceSegment persistTranscriptFinal(VoiceStreamContext context, JsonNode event, long globalSequence) {
        // 세션 종료/삭제와 동일한 row lock을 먼저 잡아 늦은 결과의 재생성을 막는다.
        VoiceSession session = requireActiveSession(context);
        // 같은 이벤트의 재수신부터 확인한다. 이미 저장한 내용이라면 새 세그먼트와 사용량을 추가하지 않는다.
        String eventId = requiredText(event, "eventId");
        VoiceSegment duplicate = segmentRepository.findByTranscriptFinalEventId(eventId).orElse(null);
        if (duplicate != null) {
            verifyIdentity(duplicate, context, globalSequence, requiredText(event, "sourceText"));
            return duplicate;
        }

        // 새 이벤트 ID라면 기존 발화 순번과 충돌하는지 확인한다.
        VoiceSegment bySequence =
                segmentRepository
                        .findBySession_IdAndChannelAndUtteranceSequence(
                                context.sessionId(), context.channel(), globalSequence)
                        .orElse(null);
        if (bySequence != null) {
            throw new BusinessException(
                    "Conflicting Final payload for Voice utterance sequence.", VoiceErrorCode.FINAL_SEQUENCE_CONFLICT);
        }

        // 저장과 사용량은 같은 트랜잭션에서 확정한다.
        long speechDurationMs = longValue(event, "speechDurationMs");
        VoiceSegment segment = VoiceSegment.transcriptFinal(
                session,
                context.channel(),
                context.channel().name() + "-" + globalSequence,
                globalSequence,
                eventId,
                longValue(event, "startedAtOffsetMs"),
                longValue(event, "endedAtOffsetMs"),
                speechDurationMs,
                nullableText(event, "detectedLanguage"),
                nullableDouble(event, "languageConfidence"),
                nullableText(event, "lockedLanguage"),
                requiredText(event, "sourceText")
        );
        segment.applySourceReadingTokens(writeJson(event.path("sourceReadingTokens")));
        // 세그먼트 ID를 확보한 뒤 그 ID로 사용량을 기록하고, 같은 트랜잭션에서 잠긴 언어를 갱신한다.
        segmentRepository.saveAndFlush(segment);
        recordUsage(session, segment, speechDurationMs);
        updateLockedLanguage(context, event);

        return segment;
    }

    /**
     * 번역 완료 이벤트를 기존 확정 원문과 결합한다. 원문 이벤트가 누락됐으면 같은 완료 이벤트로 먼저 복구한다.
     * 재수신의 식별자와 원문, 발화별 대상 언어가 일치해야 저장한다.
     */
    @Transactional
    public VoiceSegment persistCompleted(
            VoiceStreamContext context, JsonNode event, long globalSequence, long beRelayAndPersistMs) {
        // 기존 세그먼트 갱신도 terminal 상태의 저장 금지 규칙을 적용한다.
        VoiceSession session = requireActiveSession(context);
        // 같은 완료 이벤트는 기존 저장 결과를 반환한다. 다른 이벤트일 때만 원문 조회와 복구를 수행한다.
        String completedEventId = requiredText(event, "eventId");
        VoiceSegment duplicate = segmentRepository.findByPipelineCompletedEventId(completedEventId).orElse(null);
        if (duplicate != null) {
            verifyIdentity(duplicate, context, globalSequence, requiredText(event, "sourceText"));
            verifyTarget(duplicate, event);
            return duplicate;
        }

        VoiceSegment segment =
                segmentRepository
                        .findBySession_IdAndChannelAndUtteranceSequence(
                                context.sessionId(), context.channel(), globalSequence)
                        .orElseGet(() -> persistTranscriptFromCompleted(session, context, event, globalSequence));

        // 저장된 원문과 원문 확정 시 결정된 대상 언어를 확인한 뒤에만 번역과 모델 정보를 적용한다.
        if (!segment.matchesSource(requiredText(event, "sourceText"))) {
            throw new BusinessException(
                    "Completed Voice payload does not match stored transcript.",
                    VoiceErrorCode.FINAL_PAYLOAD_CONFLICT
            );
        }
        verifyTarget(segment, event);

        // 완료 단계에서 Sudachi가 일시적으로 실패했다면 확정 원문 때 저장한 읽기를 유지한다.
        String readingTokens =
                sourceReadingService.preserveStoredWhenGenerationFails(
                        writeJson(event.path("sourceReadingTokens")),
                        segment.getSourceReadingTokens(),
                        segment.getSourceText()
                );

        JsonNode latency = event.path("latency");
        JsonNode model = event.path("model");
        segment.applyCompleted(
                completedEventId,
                requiredText(event, "translatedText"),
                readingTokens,
                event.path("translationSkipped").asBoolean(false),
                nullableLong(latency, "endpointingMs"),
                nullableLong(latency, "sttFinalizeMs"),
                nullableLong(latency, "translationMs"),
                nullableLong(latency, "aiTotalAfterSpeechMs"),
                beRelayAndPersistMs,
                nullableText(model, "sttVersion"),
                nullableText(model, "translationVersion"),
                nullableText(model, "promptVersion")
        );
        updateLockedLanguage(context, event);

        return segment;
    }

    /**
     * 저장된 최종 세그먼트에 BE 중계 지연을 기록한다. 세션이 닫혔거나 해당 소유자의 세그먼트가 없으면 예외를 전달한다.
     */
    @Transactional
    public void updateRelayLatency(VoiceStreamContext context, Long segmentId, long beRelayAndPersistMs) {
        // 완료 이벤트의 후속 latency 쓰기도 미보관 삭제보다 늦게 되살아나지 않게 한다.
        requireActiveSession(context);
        VoiceSegment segment = segmentRepository.findOwnedForUpdate(segmentId, context.sessionId(), context.userId())
                                       .orElseThrow(this::notFound);
        segment.updateRelayLatency(beRelayAndPersistMs);
    }

    /**
     * 언어·번역 단계가 실패한 원문 이벤트의 기존 세그먼트에 오류를 기록한다.
     * 원문 없는 이벤트나 다른 단계의 실패를 건너뛴다. 원문이 저장되지 않은 경우 세그먼트를 새로 만들지 않는다.
     * @return 이미 성공한 발화의 늦은 실패만 false로 반환해 공개 중계도 차단한다.
     */
    @Transactional
    public boolean persistTranslationFailure(VoiceStreamContext context, JsonNode event, long globalSequence) {
        JsonNode error = event.path("error");
        String stage = nullableText(error, "stage");
        if (!("TRANSLATION".equals(stage) || "LANGUAGE".equals(stage))
                || nullableText(event, "sourceText") == null) {
            return true;
        }

        // 언어 거절도 이력에 보존하고 timeout 정리와 동일한 세션 잠금 순서를 사용한다.
        requireActiveSession(context);
        VoiceSegment segment = segmentRepository
                .findBySession_IdAndChannelAndUtteranceSequence(context.sessionId(), context.channel(), globalSequence)
                .orElse(null);
        if (segment == null) {
            return true;
        }

        // 정상 완료하거나 재시도로 복구한 번역을 앞선 시도의 지연 오류로 되돌리지 않는다.
        if (segment.getStatus() == VoiceSegmentStatus.COMPLETED) {
            return false;
        }
        segment.markTranslationFailed(nullableText(error, "code"));
        return true;
    }

    // 완료 이벤트만 받은 경우 해당 발화의 원문을 복구하고 같은 세션의 사용량을 저장한다.
    // 호출자는 세션을 잠그고 이 순번의 저장 세그먼트가 없음을 확인한 상태여야 한다.
    private VoiceSegment persistTranscriptFromCompleted(
            VoiceSession session, VoiceStreamContext context, JsonNode event, long globalSequence) {
        long speechDurationMs = longValue(event, "speechDurationMs");
        VoiceSegment segment = VoiceSegment.transcriptFinal(
                session,
                context.channel(),
                context.channel().name() + "-" + globalSequence,
                globalSequence,
                null,
                longValue(event, "startedAtOffsetMs"),
                longValue(event, "endedAtOffsetMs"),
                speechDurationMs,
                nullableText(event, "detectedLanguage"),
                nullableDouble(event, "languageConfidence"),
                nullableText(event, "lockedLanguage"),
                requiredText(event, "sourceText")
        );
        segment.applySourceReadingTokens(writeJson(event.path("sourceReadingTokens")));
        // 저장된 세그먼트 ID를 사용해야 사용량을 같은 발화에 귀속할 수 있다.
        segmentRepository.saveAndFlush(segment);
        recordUsage(session, segment, speechDurationMs);

        return segment;
    }

    // 최종 이벤트의 소유 세션 행을 잠근다. 활성 상태가 아니면 더 늦게 도착한 이벤트의 저장을 거절한다.
    private VoiceSession requireActiveSession(VoiceStreamContext context) {
        VoiceSession session =
                sessionRepository.findOwnedForUpdate(context.sessionId(), context.userId()).orElseThrow(this::notFound);

        if (!session.getStatus().isActiveLike()) {
            throw new BusinessException(
                    "Voice session no longer accepts Final events.", VoiceErrorCode.LATE_FINAL_EVENT);
        }
        return session;
    }

    // 이미 저장된 발화의 ID로 사용량 등록 여부를 확인하고 신규 사용량만 세션 누계에 반영한다.
    private void recordUsage(VoiceSession session, VoiceSegment segment, long speechDurationMs) {
        if (usageRepository.existsBySegmentId(segment.getId())) {
            return;
        }

        usageRepository.save(VoiceUsageLedger.create(session.getUser(), segment));
        session.addProcessedAudioMs(speechDurationMs);
    }

    // 이벤트에 확정 언어가 있으면 같은 트랜잭션에서 해당 채널 설정을 갱신한다.
    private void updateLockedLanguage(VoiceStreamContext context, JsonNode event) {
        String lockedLanguage = nullableText(event, "lockedLanguage");
        if (lockedLanguage != null) {
            streamCommandService.updateLockedLanguage(context, lockedLanguage);
        }
    }

    // 기존 이벤트가 요청 세션·채널·순번·원문에 모두 대응할 때만 재사용할 수 있다. 불일치는 충돌로 처리한다.
    private void verifyIdentity(
            VoiceSegment segment, VoiceStreamContext context, long globalSequence, String sourceText) {
        if (!segment.getSession().getId().equals(context.sessionId())
                || segment.getChannel() != context.channel()
                || segment.getUtteranceSequence() != globalSequence
                || !segment.matchesSource(sourceText)) {
            throw new BusinessException(
                    "Conflicting idempotent Voice Final event.", VoiceErrorCode.FINAL_EVENT_CONFLICT);
        }
    }

    // 완료 재전송도 저장한 발화와 다른 언어로 화면을 덮을 수 없다.
    private void verifyTarget(VoiceSegment segment, JsonNode event) {
        if (!Objects.equals(segment.getTargetLanguage(), requiredText(event, "targetLanguage"))) {
            throw new BusinessException("Completed Voice target language does not match the utterance.",
                    VoiceErrorCode.TARGET_LANGUAGE_CONFLICT);
        }
    }

    // 읽기 토큰을 JSON으로 저장할 문자열로 만든다. 누락 또는 null은 빈 배열로 기록한다.
    private String writeJson(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(
                    node.isMissingNode() || node.isNull() ? objectMapper.createArrayNode() : node);
        } catch (Exception e) {
            throw invalidEvent("Invalid Voice Reading token payload.");
        }
    }

    // 이벤트에서 비어 있지 않은 필수 필드를 읽는다. 누락되거나 공백뿐이면 이벤트를 거절한다.
    private String requiredText(JsonNode node, String field) {
        String value = nullableText(node, field);
        if (value == null || value.isBlank()) {
            throw invalidEvent("Missing Voice event field: " + field);
        }
        return value;
    }

    private String nullableText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private Long nullableLong(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asLong();
    }

    private Double nullableDouble(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asDouble();
    }

    // 이벤트에서 long 범위로 변환할 수 있는 필수 수치를 읽는다. 변환 불가나 누락은 스키마 오류다.
    private long longValue(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.canConvertToLong()) {
            throw invalidEvent("Invalid Voice event numeric field: " + field);
        }
        return value.asLong();
    }

    private BusinessException invalidEvent(String message) {
        return new BusinessException(message, VoiceErrorCode.INVALID_EVENT_SCHEMA);
    }

    private BusinessException notFound() {
        return new BusinessException("Voice resource was not found.", VoiceErrorCode.NOT_FOUND);
    }
}
