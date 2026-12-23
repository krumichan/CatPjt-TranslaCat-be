package jp.co.translacat.domain.voice.entity;

import jakarta.persistence.*;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceMode;
import jp.co.translacat.domain.voice.enums.VoiceSessionStatus;
import jp.co.translacat.domain.voice.enums.VoiceSourceLanguageMode;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.global.jpa.BaseAuditable;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

@Entity
@Getter
@Table(name = "voice_session",
        indexes = { @Index(name = "idx_voice_session_user_status", columnList = "user_id,status") })
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class VoiceSession extends BaseAuditable {
    @Id @Column(length = 36, nullable = false, updatable = false) private String id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16) private VoiceMode mode;

    @Enumerated(EnumType.STRING)
    @Column(name = "source_language_mode", nullable = false, length = 16)
    private VoiceSourceLanguageMode sourceLanguageMode;

    @Column(name = "target_language", nullable = false, length = 8) private String targetLanguage;

    @Column(name = "save_transcript", nullable = false) private boolean saveTranscript;

    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16) private VoiceSessionStatus status;

    @Column(nullable = false, length = 200) private String title;

    @Lob
    @Column(name = "policy_snapshot", nullable = false, columnDefinition = "LONGTEXT")
    private String policySnapshot;

    @Column(name = "started_at") private LocalDateTime startedAt;

    @Column(name = "completing_at") private LocalDateTime completingAt;

    @Column(name = "completed_at") private LocalDateTime completedAt;

    @Column(name = "processed_audio_ms", nullable = false) private long processedAudioMs;

    @Version private long version;

    private VoiceSession(User user, VoiceMode mode, VoiceSourceLanguageMode sourceLanguageMode, String targetLanguage,
            boolean saveTranscript, String policySnapshot) {
        this.id = UUID.randomUUID().toString();
        this.user = user;
        this.mode = mode;
        this.sourceLanguageMode = sourceLanguageMode;
        this.targetLanguage = targetLanguage;
        this.saveTranscript = saveTranscript;
        this.status = VoiceSessionStatus.CREATED;
        this.title = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + " 기록";
        this.policySnapshot = policySnapshot;
        this.processedAudioMs = 0L;
        this.createdBy = user.getEmail();
    }

    public static VoiceSession create(User user, VoiceMode mode, VoiceSourceLanguageMode sourceLanguageMode,
            String targetLanguage, boolean saveTranscript, String policySnapshot) {
        return new VoiceSession(user, mode, sourceLanguageMode, targetLanguage, saveTranscript, policySnapshot);
    }

    public boolean allows(VoiceChannel channel) {
        return mode.allowedChannels().contains(channel);
    }

    public void updateTitle(String title) {
        if (title == null || title.isBlank()) {
            throw new BusinessException("Voice session title must not be blank.", VoiceErrorCode.INVALID_TITLE);
        }

        this.title = title.trim();
    }

    /**
     * 열린 세션의 연결 상태를 모드별 채널 요구 수에 맞춰 갱신한다. 종료를 시작했거나 끝난 세션은 바꾸지 않는다.
     * @param streamingChannels 현재 스트리밍 중인 채널 수
     */
    public void updateConnectivity(int streamingChannels) {
        if (!status.isOpen()) {
            return;
        }

        int requiredChannelCount = mode.allowedChannels().size();

        // 필수 채널이 모두 준비된 상태를 먼저 판정한다. 시작한 이력이 있으면 일시적 채널 감소는 초기 상태로 되돌리지 않는다.
        if (streamingChannels >= requiredChannelCount) {
            status = VoiceSessionStatus.ACTIVE;
            markStarted();
            return;
        }

        if (streamingChannels > 0 || startedAt != null) {
            status = VoiceSessionStatus.DEGRADED;
            markStarted();
            return;
        }

        status = VoiceSessionStatus.CREATED;
    }

    /**
     * 열린 세션을 종료 처리 중으로 바꾸고 시작 시각을 기록한다. 이미 처리 중이면 기존 시각을 보존한다.
     * @throws BusinessException 열린 상태도 종료 처리 중도 아닌 경우
     */
    public void startCompleting() {
        if (status == VoiceSessionStatus.COMPLETING) {
            return;
        }

        if (!status.isOpen()) {
            throw new BusinessException(
                    "Voice session cannot complete from status " + status, VoiceErrorCode.INVALID_STATE);
        }

        status = VoiceSessionStatus.COMPLETING;
        completingAt = LocalDateTime.now();
    }

    /**
     * 종료 처리 중인 세션을 완료로 확정하고 완료 시각을 저장한다. 중복 완료는 기존 상태를 유지한다.
     * @throws BusinessException 종료 처리가 시작되지 않은 경우
     */
    public void complete() {
        if (status == VoiceSessionStatus.COMPLETED) {
            return;
        }

        if (status != VoiceSessionStatus.COMPLETING) {
            throw new BusinessException("Voice session is not completing.", VoiceErrorCode.INVALID_STATE);
        }

        status = VoiceSessionStatus.COMPLETED;
        completedAt = LocalDateTime.now();
    }

    /**
     * 아직 완료 또는 실패로 확정되지 않은 세션만 실패로 바꾸고 종료 시각을 남긴다.
     */
    public void fail() {
        if (status == VoiceSessionStatus.COMPLETED || status == VoiceSessionStatus.FAILED) {
            return;
        }

        status = VoiceSessionStatus.FAILED;
        completedAt = LocalDateTime.now();
    }

    public void addProcessedAudioMs(long amount) {
        if (amount < 0) {
            throw new BusinessException("Processed audio duration must be non-negative.", VoiceErrorCode.INVALID_USAGE);
        }

        processedAudioMs += amount;
    }

    private void markStarted() {
        if (startedAt == null) {
            startedAt = LocalDateTime.now();
        }
    }
}
