package jp.co.translacat.domain.voice.entity;

import jakarta.persistence.*;
import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceChannelStatus;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.global.jpa.BaseAuditable;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Entity
@Getter
@Table(name = "voice_session_channel",
        uniqueConstraints =
        { @UniqueConstraint(name = "uk_voice_session_channel", columnNames = {"session_id", "channel"}) })
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class VoiceSessionChannel extends BaseAuditable {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "session_id", nullable = false)
    private VoiceSession session;

    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16) private VoiceChannel channel;

    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private VoiceChannelStatus status;

    @Column(name = "manual_source_language", length = 8) private String manualSourceLanguage;

    @Column(name = "last_locked_language", length = 8) private String lastLockedLanguage;

    @Column(name = "active_connection_id", length = 36) private String activeConnectionId;

    @Column(name = "reconnect_count", nullable = false) private int reconnectCount;

    @Column(name = "connected_at") private LocalDateTime connectedAt;

    @Column(name = "disconnected_at") private LocalDateTime disconnectedAt;

    @Version private long version;

    private VoiceSessionChannel(VoiceSession session, VoiceChannel channel, String manualSourceLanguage) {
        if (!session.allows(channel)) {
            throw new BusinessException("Channel is not allowed for voice mode.", VoiceErrorCode.CHANNEL_NOT_ALLOWED);
        }

        this.session = session;
        this.channel = channel;
        this.manualSourceLanguage = manualSourceLanguage;
        this.status = VoiceChannelStatus.DISCONNECTED;
    }

    public static VoiceSessionChannel create(VoiceSession session, VoiceChannel channel, String manualSourceLanguage) {
        return new VoiceSessionChannel(session, channel, manualSourceLanguage);
    }

    /**
     * 비어 있는 채널에 현재 소켓 ID를 등록한다. 이전에 실제 스트리밍한 채널은 재연결 횟수도 증가한다.
     * @param connectionId 새 공개 연결의 식별자
     * @throws BusinessException 채널이 이미 다른 활성 연결을 갖고 있는 경우
     */
    public void connecting(String connectionId) {
        if (activeConnectionId != null) {
            throw new BusinessException(
                    "Voice channel already has an active connection.", VoiceErrorCode.CHANNEL_ALREADY_CONNECTED);
        }

        // 동시에 두 소켓을 쓸 수 없음을 확인한 뒤 연결 이력이 있을 때만 재연결을 집계한다.
        if (connectedAt != null) {
            reconnectCount++;
        }

        activeConnectionId = connectionId;
        status = VoiceChannelStatus.CONNECTING;
    }

    /**
     * 현재 소켓이 준비됐음을 기록하고 이전 연결 종료 시각을 지운다.
     * @param connectionId 준비를 알린 소켓 ID
     * @throws BusinessException 현재 활성 연결과 일치하지 않는 경우
     */
    public void streaming(String connectionId) {
        requireConnection(connectionId);

        status = VoiceChannelStatus.STREAMING;
        connectedAt = LocalDateTime.now();
        disconnectedAt = null;
    }

    public void backpressured(String connectionId) {
        requireConnection(connectionId);
        status = VoiceChannelStatus.BACKPRESSURED;
    }

    public void resumed(String connectionId) {
        requireConnection(connectionId);
        status = VoiceChannelStatus.STREAMING;
    }

    /**
     * 현재 소켓의 채널을 재연결 가능 상태로 전환하고 활성 소켓 ID를 비운다.
     * @param connectionId 재연결 사유가 관측된 현재 소켓 ID
     * @throws BusinessException 이전 소켓의 늦은 이벤트인 경우
     */
    public void reconnecting(String connectionId) {
        requireConnection(connectionId);

        status = VoiceChannelStatus.RECONNECTING;
        activeConnectionId = null;
        disconnectedAt = LocalDateTime.now();
    }

    /**
     * 현재 소켓의 오류 상태와 해제 시각을 기록한다. 해당 소켓 ID를 비워 이후 이벤트가 상태를 다시 바꾸지 못하게 한다.
     * @param connectionId 오류가 발생한 현재 소켓 ID
     * @throws BusinessException 현재 활성 연결과 일치하지 않는 경우
     */
    public void error(String connectionId) {
        requireConnection(connectionId);

        status = VoiceChannelStatus.ERROR;
        activeConnectionId = null;
        disconnectedAt = LocalDateTime.now();
    }

    /**
     * 현재 활성 소켓의 해제를 기록한다. 확인할 활성 소켓이 없거나 늦게 도착한 이전 소켓 콜백이면 무시한다.
     * @param connectionId 종료 이벤트를 낸 소켓 ID
     */
    public void disconnected(String connectionId) {
        if (activeConnectionId == null || !activeConnectionId.equals(connectionId)) {
            return;
        }

        status = VoiceChannelStatus.DISCONNECTED;
        activeConnectionId = null;
        disconnectedAt = LocalDateTime.now();
    }

    public void lockLanguage(String language) {
        lastLockedLanguage = language;
    }

    private void requireConnection(String connectionId) {
        if (activeConnectionId == null || !activeConnectionId.equals(connectionId)) {
            throw new BusinessException("Stale voice connection.", VoiceErrorCode.STALE_CONNECTION);
        }
    }
}
