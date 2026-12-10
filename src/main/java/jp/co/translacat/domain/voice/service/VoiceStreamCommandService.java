package jp.co.translacat.domain.voice.service;

import jp.co.translacat.domain.voice.config.VoicePolicyProperties;
import jp.co.translacat.domain.voice.entity.VoiceSession;
import jp.co.translacat.domain.voice.entity.VoiceSessionChannel;
import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceChannelStatus;
import jp.co.translacat.domain.voice.model.VoiceStreamContext;
import jp.co.translacat.domain.voice.repository.VoiceSegmentRepository;
import jp.co.translacat.domain.voice.repository.VoiceSessionChannelRepository;
import jp.co.translacat.domain.voice.repository.VoiceSessionRepository;
import jp.co.translacat.domain.voice.repository.VoiceUsageLedgerRepository;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.global.exception.BusinessException;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.EnumSet;

/**
 * 音声セッションとチャネルの接続状態を、所有者の確認と行ロックを伴うトランザクションで更新する。
 */
@Service
@RequiredArgsConstructor
public class VoiceStreamCommandService {
    private static final EnumSet<VoiceChannelStatus> OPERATIONAL_STATUSES =
            EnumSet.of(VoiceChannelStatus.STREAMING, VoiceChannelStatus.BACKPRESSURED);

    private final VoiceSessionRepository sessionRepository;
    private final VoiceSessionChannelRepository channelRepository;
    private final VoiceSegmentRepository segmentRepository;
    private final VoiceUsageLedgerRepository usageRepository;
    private final VoicePolicyProperties policy;

    /**
     * 指定ユーザーのセッションとチャネルを接続準備中にし、音声中継で使うコンテキストを返す。
     * 所有権、セッション状態、利用時間の上限を満たさない場合は BusinessException で終了する。
     * @return 処理ポリシー、言語設定、保存済みの最大セグメント番号を含む接続コンテキスト
     */
    @Transactional
    public VoiceStreamContext open(Long userId, String sessionId, VoiceChannel channel, String connectionId) {
        VoiceSession session = sessionRepository.findOwnedForUpdate(sessionId, userId).orElseThrow(this::notFound);

        // セッションを先にロックし、状態と利用枠を確認してからチャネルを接続準備中へ進める。
        validateStreamable(userId, session);

        VoiceSessionChannel sessionChannel =
                channelRepository.findOwnedForUpdate(sessionId, channel, userId).orElseThrow(this::notFound);
        sessionChannel.connecting(connectionId);

        // 接続準備後の言語設定と保存済みシーケンスを中継側に渡し、後続セグメントの採番に使う。
        return new VoiceStreamContext(
                userId,
                sessionId,
                channel,
                connectionId,
                session.getMode(),
                session.getSourceLanguageMode(),
                sessionChannel.getManualSourceLanguage(),
                sessionChannel.getLastLockedLanguage(),
                session.getTargetLanguage(),
                session.getPolicySnapshot(),
                segmentRepository.findMaxSequence(sessionId, channel)
        );
    }

    /**
     * 音声中継が準備できた接続のチャネルを配信中に更新する。
     * 準備中にセッションが閉じた場合は BusinessException を送出し、配信中には遷移しない。
     */
    @Transactional
    public void markStreaming(VoiceStreamContext context) {
        VoiceSession session = requireSession(context);
        // open 이후 registry 등록/AI 연결 사이에 세션 완료가 먼저 일어날 수 있다.
        if (!session.getStatus().isOpen()) {
            throw new BusinessException(
                    "Voice session finished before the stream became ready.",
                    VoiceErrorCode.SESSION_NOT_STREAMABLE
            );
        }

        // 準備したチャネルの状態を更新してから、全チャネルの状態をセッションに反映する。
        VoiceSessionChannel channel = requireChannel(context);
        channel.streaming(context.connectionId());
        recomputeSession(session);
    }

    /**
     * 接続のチャネルを送信抑制中にし、同じトランザクションでセッションの接続状態を集計する。
     */
    @Transactional
    public void markBackpressured(VoiceStreamContext context) {
        VoiceSession session = requireSession(context);
        VoiceSessionChannel channel = requireChannel(context);
        channel.backpressured(context.connectionId());
        recomputeSession(session);
    }

    /**
     * 接続で障害が発生したチャネルの状態を更新し、残ったチャネルからセッションの接続状態を集計する。
     */
    @Transactional
    public void markError(VoiceStreamContext context) {
        VoiceSession session = requireSession(context);
        VoiceSessionChannel channel = requireChannel(context);
        channel.error(context.connectionId());
        recomputeSession(session);
    }

    /**
     * 切断した接続のチャネル状態を更新する。セッションやチャネルが既に削除されていれば何も行わない。
     */
    @Transactional
    public void markDisconnected(VoiceStreamContext context) {
        VoiceSession session = sessionRepository.findOwnedForUpdate(context.sessionId(), context.userId()).orElse(null);
        if (session == null) {
            return;
        }

        // 終了処理と競合し得るため、セッションの存在を確認した後もチャネルの不在を許容する。
        VoiceSessionChannel channel =
                channelRepository.findOwnedForUpdate(context.sessionId(), context.channel(), context.userId())
                        .orElse(null);
        if (channel == null) {
            return;
        }

        channel.disconnected(context.connectionId());
        recomputeSession(session);
    }

    /**
     * 指定チャネルに確定した言語を保存する。null または空白だけの場合は現在の値を維持する。
     * 有効な言語が指定され、所有するセッションかチャネルがなければ BusinessException を送出する。
     */
    @Transactional
    public void updateLockedLanguage(VoiceStreamContext context, String language) {
        if (language == null || language.isBlank()) {
            return;
        }

        requireSession(context);
        VoiceSessionChannel channel = requireChannel(context);
        channel.lockLanguage(language);
    }

    // 接続可能な状態、セッション上限、当日の利用枠の順に確認する。最初に失敗した制約のエラーを返す。
    private void validateStreamable(Long userId, VoiceSession session) {
        if (!session.getStatus().isOpen()) {
            throw new BusinessException(
                    "Voice session is not open for streaming.", VoiceErrorCode.SESSION_NOT_STREAMABLE);
        }

        if (session.getProcessedAudioMs() >= policy.getMaxSessionMs()) {
            throw new BusinessException(
                    "Voice session duration limit has been reached.", VoiceErrorCode.SESSION_LIMIT_EXCEEDED);
        }

        // セッションの状態と個別上限を通過した場合に、利用台帳からユーザーの当日累計を読む。
        long usedToday = usageRepository.sumProcessedAudioMs(userId, LocalDate.now());
        if (usedToday >= policy.getDailyLimitMs()) {
            throw new BusinessException(
                    "Daily Voice usage limit has been reached.", VoiceErrorCode.DAILY_LIMIT_EXCEEDED);
        }
    }

    // コンテキストの所有者に一致するセッションを更新用にロックする。見つからなければ共通の不在エラーを使う。
    private VoiceSession requireSession(VoiceStreamContext context) {
        return sessionRepository.findOwnedForUpdate(context.sessionId(), context.userId()).orElseThrow(this::notFound);
    }

    // 所有者とチャネル名が一致する行を更新用にロックする。セッション行の取得後に呼ぶ。
    private VoiceSessionChannel requireChannel(VoiceStreamContext context) {
        return channelRepository.findOwnedForUpdate(context.sessionId(), context.channel(), context.userId())
                .orElseThrow(this::notFound);
    }

    // 配信中と送信抑制中のチャネルを接続中として数え、呼び出し元がロックしたセッションを更新する。
    private void recomputeSession(VoiceSession session) {
        long operationalChannels =
                channelRepository.countBySession_IdAndStatusIn(session.getId(), OPERATIONAL_STATUSES);

        session.updateConnectivity(Math.toIntExact(operationalChannels));
    }

    // 所有する音声リソースを取得できなかった場合の共通エラーを作る。
    private BusinessException notFound() {
        return new BusinessException("Voice stream resource was not found.", VoiceErrorCode.NOT_FOUND);
    }
}
