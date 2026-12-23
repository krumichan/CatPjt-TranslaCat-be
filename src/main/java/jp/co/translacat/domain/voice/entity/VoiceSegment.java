package jp.co.translacat.domain.voice.entity;

import jakarta.persistence.*;
import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceSegmentStatus;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.domain.voice.support.VoiceMeetingLanguages;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.global.jpa.Base;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.Objects;

@Entity
@Getter
@Table(name = "voice_segment",
        uniqueConstraints =
        {
            @UniqueConstraint(
                    name = "uk_voice_segment_sequence", columnNames = {"session_id", "channel", "utterance_sequence"})
            ,
                    @UniqueConstraint(
                            name = "uk_voice_segment_transcript_event", columnNames = "transcript_final_event_id"),
                    @UniqueConstraint(
                            name = "uk_voice_segment_completed_event", columnNames = "pipeline_completed_event_id")
        },
        indexes = { @Index(name = "idx_voice_segment_session", columnList = "session_id,id") })
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class VoiceSegment extends Base {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "session_id", nullable = false)
    private VoiceSession session;

    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16) private VoiceChannel channel;

    @Column(name = "utterance_key", nullable = false, length = 120) private String utteranceKey;

    @Column(name = "utterance_sequence", nullable = false) private long utteranceSequence;

    @Column(name = "transcript_final_event_id", length = 100) private String transcriptFinalEventId;

    @Column(name = "pipeline_completed_event_id", length = 100) private String pipelineCompletedEventId;

    @Column(name = "started_at_offset_ms", nullable = false) private long startedAtOffsetMs;

    @Column(name = "ended_at_offset_ms", nullable = false) private long endedAtOffsetMs;

    @Column(name = "speech_duration_ms", nullable = false) private long speechDurationMs;

    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 24) private VoiceSegmentStatus status;

    @Column(name = "detected_language", length = 8) private String detectedLanguage;

    @Column(name = "language_confidence") private Double languageConfidence;

    @Column(name = "locked_language", length = 8) private String lockedLanguage;

    @Lob @Column(name = "source_text", columnDefinition = "LONGTEXT") private String sourceText;

    @Lob @Column(name = "source_reading_tokens", columnDefinition = "LONGTEXT") private String sourceReadingTokens;

    @Column(name = "target_language", nullable = false, length = 8) private String targetLanguage;

    @Lob @Column(name = "translated_text", columnDefinition = "LONGTEXT") private String translatedText;

    @Column(name = "translation_skipped", nullable = false) private boolean translationSkipped;

    @Column(name = "error_code", length = 100) private String errorCode;

    @Column(name = "retry_count", nullable = false) private int retryCount;

    @Column(name = "endpointing_ms") private Long endpointingMs;

    @Column(name = "stt_finalize_ms") private Long sttFinalizeMs;

    @Column(name = "translation_ms") private Long translationMs;

    @Column(name = "ai_total_after_speech_ms") private Long aiTotalAfterSpeechMs;

    @Column(name = "be_relay_and_persist_ms") private Long beRelayAndPersistMs;

    @Column(name = "total_after_speech_ms") private Long totalAfterSpeechMs;

    @Column(name = "stt_model_version", length = 200) private String sttModelVersion;

    @Column(name = "translation_model_version", length = 200) private String translationModelVersion;

    @Column(name = "prompt_version", length = 100) private String promptVersion;

    @Column(name = "completed_at") private LocalDateTime completedAt;

    @Version private long version;

    private VoiceSegment(VoiceSession session, VoiceChannel channel, String utteranceKey, long utteranceSequence,
            String transcriptFinalEventId, long startedAtOffsetMs, long endedAtOffsetMs, long speechDurationMs,
            String detectedLanguage, Double languageConfidence, String lockedLanguage, String sourceText) {
        validateOffsets(startedAtOffsetMs, endedAtOffsetMs, speechDurationMs);

        this.session = session;
        this.channel = channel;
        this.utteranceKey = utteranceKey;
        this.utteranceSequence = utteranceSequence;
        this.transcriptFinalEventId = transcriptFinalEventId;
        this.startedAtOffsetMs = startedAtOffsetMs;
        this.endedAtOffsetMs = endedAtOffsetMs;
        this.speechDurationMs = speechDurationMs;
        this.detectedLanguage = detectedLanguage;
        this.languageConfidence = languageConfidence;
        this.lockedLanguage = lockedLanguage;
        this.sourceText = sourceText;

        // 번역 실패 후 재시도하거나 완료 이벤트로 복원할 때도 같은 발화의 방향을 유지한다.
        var meetingLanguages = VoiceMeetingLanguages.fromSnapshot(
                session.getPolicySnapshot(), session.getSourceLanguageMode(), session.getTargetLanguage());
        this.targetLanguage = VoiceMeetingLanguages.targetFor(
                meetingLanguages, session.getTargetLanguage(), detectedLanguage);
        this.status = VoiceSegmentStatus.TRANSLATING;
        this.translationSkipped = false;
        this.retryCount = 0;
    }

    public static VoiceSegment transcriptFinal(VoiceSession session, VoiceChannel channel, String utteranceKey,
            long utteranceSequence, String transcriptFinalEventId, long startedAtOffsetMs, long endedAtOffsetMs,
            long speechDurationMs, String detectedLanguage, Double languageConfidence, String lockedLanguage,
            String sourceText) {
        return new VoiceSegment(session, channel, utteranceKey, utteranceSequence, transcriptFinalEventId,
                startedAtOffsetMs, endedAtOffsetMs, speechDurationMs, detectedLanguage, languageConfidence,
                lockedLanguage, sourceText);
    }

    public boolean matchesSource(String sourceText) {
        return Objects.equals(this.sourceText, sourceText);
    }

    public void applySourceReadingTokens(String readingTokens) {
        sourceReadingTokens = readingTokens;
    }

    /**
     * 같은 발화의 완료 이벤트로 번역, 읽기 토큰, 사용 모델 및 지연 시간을 반영하고 이전 오류를 제거한다.
     * @param completedEventId 현재 발화에 하나만 연결할 완료 이벤트 ID
     * @param translatedText 확정 번역 결과
     * @param readingTokens 확정 원문 읽기의 저장 형식
     * @param translationSkipped AI가 번역을 생략했는지 여부
     * @param endpointingMs 발화 종료 감지 시간
     * @param sttFinalizeMs 음성 인식 확정 시간
     * @param translationMs 번역 처리 시간
     * @param aiTotalAfterSpeechMs 발화 뒤 AI 전체 지연
     * @param beRelayAndPersistMs BE 중계와 저장 지연
     * @param sttModelVersion 인식 모델 버전
     * @param translationModelVersion 번역 모델 버전
     * @param promptVersion 번역 지시 버전
     * @throws BusinessException 이미 기록한 것과 다른 완료 이벤트가 도착한 경우
     */
    public void applyCompleted(String completedEventId, String translatedText, String readingTokens,
            boolean translationSkipped, Long endpointingMs, Long sttFinalizeMs, Long translationMs,
            Long aiTotalAfterSpeechMs, Long beRelayAndPersistMs, String sttModelVersion, String translationModelVersion,
            String promptVersion) {
        if (pipelineCompletedEventId != null && !pipelineCompletedEventId.equals(completedEventId)) {
            throw new BusinessException(
                    "Conflicting completed event for voice segment.", VoiceErrorCode.FINAL_EVENT_CONFLICT);
        }

        // 완료 이벤트의 동일성을 확인한 뒤에만 저장할 번역 상태와 결과를 덮어쓴다.
        pipelineCompletedEventId = completedEventId;
        this.translatedText = translatedText;
        sourceReadingTokens = readingTokens;
        this.translationSkipped = translationSkipped;
        errorCode = null;
        status = VoiceSegmentStatus.COMPLETED;

        // 확정 결과와 연결되는 지연 시간 및 모델 버전을 같은 발화에 기록한다.
        this.endpointingMs = endpointingMs;
        this.sttFinalizeMs = sttFinalizeMs;
        this.translationMs = translationMs;
        this.aiTotalAfterSpeechMs = aiTotalAfterSpeechMs;
        this.beRelayAndPersistMs = beRelayAndPersistMs;
        totalAfterSpeechMs = safeAdd(aiTotalAfterSpeechMs, beRelayAndPersistMs);
        this.sttModelVersion = sttModelVersion;
        this.translationModelVersion = translationModelVersion;
        this.promptVersion = promptVersion;
        completedAt = LocalDateTime.now();
    }

    public void updateRelayLatency(long beRelayAndPersistMs) {
        this.beRelayAndPersistMs = Math.max(0L, beRelayAndPersistMs);
        totalAfterSpeechMs = safeAdd(aiTotalAfterSpeechMs, this.beRelayAndPersistMs);
    }

    /**
     * 원문을 보존하고 번역을 실패 상태로 옮겨 오류 분류와 종료 시각을 기록한다.
     * @param errorCode 호출자가 정한 공개 실패 코드
     */
    public void markTranslationFailed(String errorCode) {
        this.errorCode = errorCode;
        status = VoiceSegmentStatus.TRANSLATION_FAILED;
        completedAt = LocalDateTime.now();
    }

    /**
     * 재시도 결과를 같은 발화에 저장하고 오류를 제거하며 제한에 사용할 재시도 수를 올린다.
     * @param translatedText 재시도에서 얻은 번역
     * @param readingTokens 원문에 대응하는 읽기 토큰 저장값
     * @param translationSkipped 번역을 생략했는지 여부
     * @param translationModelVersion 재시도 모델 버전
     * @param promptVersion 재시도 지시 버전
     */
    public void applyRetry(String translatedText, String readingTokens, boolean translationSkipped,
            String translationModelVersion, String promptVersion) {
        retryCount++;
        this.translatedText = translatedText;
        sourceReadingTokens = readingTokens;
        this.translationSkipped = translationSkipped;
        this.translationModelVersion = translationModelVersion;
        this.promptVersion = promptVersion;
        // 결과와 모델 정보를 먼저 갱신한 뒤 이전 실패를 지우고 완료 상태로 전환한다.
        errorCode = null;
        status = VoiceSegmentStatus.COMPLETED;
        completedAt = LocalDateTime.now();
    }

    private static void validateOffsets(long startedAtOffsetMs, long endedAtOffsetMs, long speechDurationMs) {
        if (startedAtOffsetMs < 0 || endedAtOffsetMs < startedAtOffsetMs || speechDurationMs < 0) {
            throw new BusinessException("Invalid voice segment offsets.", VoiceErrorCode.INVALID_SEGMENT_OFFSET);
        }
    }

    private static Long safeAdd(Long first, Long second) {
        if (first == null && second == null) {
            return null;
        }

        return (first == null ? 0L : first) + (second == null ? 0L : second);
    }
}
