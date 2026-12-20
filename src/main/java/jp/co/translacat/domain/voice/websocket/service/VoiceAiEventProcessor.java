package jp.co.translacat.domain.voice.websocket.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jp.co.translacat.domain.voice.entity.VoiceSegment;
import jp.co.translacat.domain.voice.enums.VoiceAiEventType;
import jp.co.translacat.domain.voice.service.VoiceFinalResultCommandService;
import jp.co.translacat.domain.voice.service.VoiceSourceReadingService;
import jp.co.translacat.domain.voice.service.VoiceStreamCommandService;
import jp.co.translacat.domain.voice.service.VoiceUsageQueryService;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.domain.voice.support.VoiceMeetingLanguages;
import jp.co.translacat.global.exception.BusinessException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
@Slf4j
public class VoiceAiEventProcessor {
    private static final int MAX_PREVIEW_TEXT_LENGTH = 10_000;
    private static final long MAX_SAFE_REVISION = 9_007_199_254_740_991L;

    private final ObjectMapper objectMapper;
    private final VoiceFinalResultCommandService finalResultCommandService;
    private final VoiceStreamCommandService streamCommandService;
    private final VoiceUsageQueryService usageQueryService;
    private final VoiceSourceReadingService sourceReadingService;

    /**
     * 연결 범위를 확인한 AI 이벤트를 공개 중계 형식으로 변환하고 필요한 스트림·저장 상태를 반영한다.
     * @param connection 검증에 사용할 공개 스트림 연결과 발화 번호 상태
     * @param rawJson AI 소켓에서 수신한 단일 JSON 이벤트
     * @return 공개 이벤트 또는 숨김 표시. 닫기와 사용 한도 도달 여부도 포함한다.
     * @throws BusinessException 이벤트 형식 또는 세션·채널 범위가 맞지 않는 경우
     */
    public ProcessedEvent process(VoiceRelayConnection connection, String rawJson) {
        // AI 이벤트를 검증하고 동일 연결의 세션·채널임이 확인될 때만 발화 번호를 중계 범위로 변환한다.
        ObjectNode event = parseObject(rawJson);
        VoiceAiEventType type = parseEventType(requiredText(event, "type"));

        requiredText(event, "eventId");
        validateScope(connection, event);

        // 연결마다 달라지는 번호를 변환해 공개 이벤트, 저장, 미리보기 순서가 같은 발화를 가리키게 한다.
        Long globalSequence = remapSequence(connection, event);
        if (globalSequence != null) {
            event.put("utteranceSequence", globalSequence);
            event.put("utteranceKey", connection.context().channel().name() + "-" + globalSequence);
        }

        // 사전 검증이 끝난 이벤트만 이벤트별 저장 또는 중계로 보낸다.
        return switch (type) {
            case STREAM_READY -> processStreamReady(connection, event);
            case TRANSCRIPT_PARTIAL -> processPartial(connection, event, globalSequence);
            case TRANSCRIPT_FINAL -> processFinal(connection, event, globalSequence);
            case VOICE_PIPELINE_COMPLETED -> processCompleted(connection, event, globalSequence);
            case VOICE_PIPELINE_FAILED -> processFailed(connection, event, globalSequence);
            case NO_SPEECH -> processNoSpeech(connection, event, globalSequence);
            case BACKPRESSURE -> processBackpressure(connection, event);
            case STREAM_CLOSED -> processStreamClosed(connection, event);
            case SPEECH_STARTED -> normal(VoiceAiEventType.SPEECH_STARTED, event);
        };
    }

    // 이미 닫기를 요청한 연결에서는 ready를 숨기고, 그 외에는 스트리밍 상태를 저장한 이벤트를 반환한다.
    private ProcessedEvent processStreamReady(VoiceRelayConnection connection, ObjectNode event) {
        // 연결 준비 중 종료한 채널을 늦은 ready 이벤트로 다시 활성화하지 않는다.
        if (connection.isCloseRequested()) {
            return ProcessedEvent.suppressed(VoiceAiEventType.STREAM_READY);
        }

        streamCommandService.markStreaming(connection.context());
        return normal(VoiceAiEventType.STREAM_READY, event);
    }

    // 확정 번호·revision·표시 문자열과 대상 언어를 확인한 미리보기만 공개 중계에 보낸다.
    private ProcessedEvent processPartial(
            VoiceRelayConnection connection, ObjectNode event, Long globalSequence) {
        requireSequence(globalSequence, "Partial");
        long revision = requiredPreviewRevision(event);
        validatePreviewText(requiredText(event, "sourceText"), "sourceText");

        // 임시 번역은 원문과 같은 revision의 전체 스냅샷이다. 저장과 사용량에는 반영하지 않는다.
        JsonNode translatedText = event.get("translatedText");
        boolean hasTranslation = translatedText != null && !translatedText.isNull();
        if (hasTranslation) {
            validatePreviewText(requiredText(event, "translatedText"), "translatedText");
        }
        JsonNode targetLanguage = event.get("targetLanguage");
        if (hasTranslation || (targetLanguage != null && !targetLanguage.isNull())) {
            var context = connection.context();
            String expected = VoiceMeetingLanguages.targetFor(context.meetingLanguages(),
                    context.targetLanguage(), event.path("detectedLanguage").textValue());
            if (!expected.equals(requiredText(event, "targetLanguage"))) {
                throw invalidSchema("Partial target language does not match the Voice session.");
            }
        }

        // 확정 결과 또는 더 최신 스냅샷이 도착한 발화를 늦은 preview로 되돌리지 않는다.
        if (!connection.acceptPartial(globalSequence, revision)) {
            return ProcessedEvent.suppressed(VoiceAiEventType.TRANSCRIPT_PARTIAL);
        }
        return normal(VoiceAiEventType.TRANSCRIPT_PARTIAL, event);
    }

    // 클라이언트가 정확히 표현할 수 있는 양의 정수 revision을 반환한다. 그 외 값은 스키마 오류다.
    private long requiredPreviewRevision(ObjectNode event) {
        JsonNode value = event.get("revision");
        if (value == null
                || !value.isIntegralNumber()
                || !value.canConvertToLong()
                || value.asLong() < 1L
                || value.asLong() > MAX_SAFE_REVISION) {
            throw invalidSchema("Partial revision must be a positive safe integer.");
        }
        return value.asLong();
    }

    private void validatePreviewText(String value, String field) {
        if (value.codePointCount(0, value.length()) > MAX_PREVIEW_TEXT_LENGTH) {
            throw invalidSchema("Voice preview field is too long: " + field);
        }
    }

    // 읽기 토큰을 붙여 확정 원문을 저장하고 같은 발화의 미리보기를 닫은 뒤 공개 확정 이벤트를 구성한다.
    private ProcessedEvent processFinal(VoiceRelayConnection connection, ObjectNode event, Long globalSequence) {
        requireSequence(globalSequence, "Final");

        // 확정 원문을 먼저 로컬 Sudachi로 분석해 번역 대기 중인 화면과 저장 이력에 즉시 반영한다.
        event.set("sourceReadingTokens", sourceReadingService.forFinal(connection.context(), event));
        finalResultCommandService.persistTranscriptFinal(connection.context(), event, globalSequence);
        connection.markFinalized(globalSequence);

        return normal(VoiceAiEventType.TRANSCRIPT_FINAL, event);
    }

    // 완료 결과와 중계 지연을 저장한 뒤 공개 결과를 보낸다. 사용량 한도 도달 여부도 함께 반환한다.
    private ProcessedEvent processCompleted(
            VoiceRelayConnection connection, ObjectNode event, Long globalSequence) {
        requireSequence(globalSequence, "Completed");

        long startedNanos = System.nanoTime();
        // AI의 읽기 토큰에 의존하지 않고 완료 이벤트와 DB에 동일한 BE 생성 결과를 기록한다.
        event.set("sourceReadingTokens", sourceReadingService.forFinal(connection.context(), event));
        VoiceSegment segment =
                finalResultCommandService.persistCompleted(connection.context(), event, globalSequence, 0L);

        // 확정 원문의 저장된 읽기를 재사용한 경우에도 public 완료 이벤트를 DB 결과와 일치시킨다.
        try {
            if (segment.getSourceReadingTokens() != null) {
                event.set("sourceReadingTokens", objectMapper.readTree(segment.getSourceReadingTokens()));
            }
        } catch (Exception ignored) {
            // 읽기 JSON의 손상은 번역 완료 이벤트를 막지 않는다.
        }

        // 저장이 끝난 뒤 중계 시간을 산정하고, 더 빠른 미리보기가 나중에 화면을 덮지 못하도록 발화를 확정한다.
        long relayPersistMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
        finalResultCommandService.updateRelayLatency(connection.context(), segment.getId(), relayPersistMs);
        connection.markFinalized(globalSequence);

        // 공개할 때는 내부 모델명을 제외하고 AI 지연과 BE 중계 지연을 합산한다.
        event.remove("model");
        ObjectNode latency = event.with("latency");
        latency.put("beRelayAndPersistMs", relayPersistMs);
        long aiMs = latency.path("aiTotalAfterSpeechMs").asLong(0L);
        latency.put("totalAfterSpeechMs", aiMs + relayPersistMs);

        boolean limitReached =
                usageQueryService.isLimitReached(connection.context().userId(), connection.context().sessionId());

        return new ProcessedEvent(VoiceAiEventType.VOICE_PIPELINE_COMPLETED, write(event), false, limitReached);
    }

    // 원문 없이 실패 단계를 기록한다. 발화 번호가 있으면 번역 실패를 저장하고 같은 번호의 미리보기를 닫는다.
    private ProcessedEvent processFailed(VoiceRelayConnection connection, ObjectNode event, Long globalSequence) {
        // STT 단계 실패는 원문/DB 행이 없을 수 있으므로 내용 없이 세션과 실패 단계만 추적한다.
        JsonNode error = event.path("error");
        log.warn("Voice pipeline failed session={} channel={} sequence={} code={} stage={} retryable={}",
                connection.context().sessionId(), connection.context().channel(), globalSequence,
                error.path("code").asText("UNKNOWN"), error.path("stage").asText("UNKNOWN"),
                error.path("retryable").asBoolean(false));

        // 확정할 발화가 있는 실패만 저장 현황과 발화 순서에 반영한다.
        if (globalSequence != null) {
            boolean relay = finalResultCommandService.persistTranslationFailure(connection.context(), event,
                    globalSequence);
            connection.markFinalized(globalSequence);
            if (!relay) {
                return ProcessedEvent.suppressed(VoiceAiEventType.VOICE_PIPELINE_FAILED);
            }
        }

        return normal(VoiceAiEventType.VOICE_PIPELINE_FAILED, event);
    }

    private ProcessedEvent processNoSpeech(VoiceRelayConnection connection, ObjectNode event, Long globalSequence) {
        if (globalSequence != null) {
            connection.markFinalized(globalSequence);
        }

        return normal(VoiceAiEventType.NO_SPEECH, event);
    }

    private ProcessedEvent processBackpressure(VoiceRelayConnection connection, ObjectNode event) {
        streamCommandService.markBackpressured(connection.context());
        return normal(VoiceAiEventType.BACKPRESSURE, event);
    }

    private ProcessedEvent processStreamClosed(VoiceRelayConnection connection, ObjectNode event) {
        streamCommandService.markDisconnected(connection.context());
        return new ProcessedEvent(VoiceAiEventType.STREAM_CLOSED, write(event), true, false);
    }

    private ProcessedEvent normal(VoiceAiEventType type, ObjectNode event) {
        return new ProcessedEvent(type, write(event), false, false);
    }

    private VoiceAiEventType parseEventType(String type) {
        try {
            return VoiceAiEventType.valueOf(type);
        } catch (IllegalArgumentException e) {
            throw invalidSchema("Unsupported Voice AI event type: " + type);
        }
    }

    // 번호가 없는 이벤트는 null로 두고 존재하는 정수 번호만 연결의 공개 순서로 바꾼다.
    private Long remapSequence(VoiceRelayConnection connection, ObjectNode event) {
        JsonNode value = event.get("utteranceSequence");
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw invalidSchema("utteranceSequence must be an integer.");
        }

        return connection.globalSequence(value.asLong());
    }

    private void validateScope(VoiceRelayConnection connection, ObjectNode event) {
        if (!connection.context().sessionId().equals(requiredText(event, "sessionId"))
                || !connection.context().channel().name().equals(requiredText(event, "channel"))) {
            throw new BusinessException(
                    "Voice AI event scope does not match the public stream.", VoiceErrorCode.AI_EVENT_SCOPE_MISMATCH);
        }
    }

    // JSON 객체 한 개를 반환한다. 객체가 아니거나 파싱에 실패하면 공개 이벤트 스키마 오류를 낸다.
    private ObjectNode parseObject(String rawJson) {
        try {
            JsonNode node = objectMapper.readTree(rawJson);
            if (!node.isObject()) {
                throw invalidSchema("Voice AI event must be a JSON object.");
            }
            return (ObjectNode) node;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw invalidSchema("Voice AI event is not valid JSON.");
        }
    }

    // 필수 문자열을 읽어 돌려준다. 누락, null, 빈 내용, 다른 JSON 타입은 거절한다.
    private String requiredText(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || value.isNull() || !value.isTextual() || value.asText().isBlank()) {
            throw invalidSchema("Missing Voice AI event field: " + field);
        }
        return value.asText();
    }

    private void requireSequence(Long sequence, String eventName) {
        if (sequence == null) {
            throw invalidSchema(eventName + " event requires utteranceSequence.");
        }
    }

    private String write(JsonNode event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (Exception e) {
            throw invalidSchema("Failed to serialize Voice public event.");
        }
    }

    private BusinessException invalidSchema(String message) {
        return new BusinessException(message, VoiceErrorCode.INVALID_EVENT_SCHEMA);
    }

    public record
            ProcessedEvent(VoiceAiEventType type, String publicJson, boolean streamClosed, boolean usageLimitReached) {
        public static ProcessedEvent suppressed(VoiceAiEventType type) {
            return new ProcessedEvent(type, null, false, false);
        }

        public boolean suppressed() {
            return publicJson == null;
        }
    }
}
