package jp.co.translacat.domain.voice.websocket.service;

import jp.co.translacat.domain.voice.config.VoicePolicyProperties;
import jp.co.translacat.domain.voice.model.VoiceStreamContext;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.domain.voice.support.VoicePolicy;
import jp.co.translacat.global.exception.BusinessException;

import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public class VoiceRelayConnection implements VoiceConnectionRegistry.GracefulConnection {
    private static final long MAX_SAFE_UTTERANCE_SEQUENCE = 9_007_199_254_740_991L;

    private final VoiceStreamContext context;
    private final WebSocketSession publicSession;
    private final VoicePolicyProperties policy;
    private final Consumer<Throwable> asyncError;
    private final ArrayDeque<byte[]> preReadyAudio = new ArrayDeque<>();
    private final Map<Long, Long> partialRevisions = new ConcurrentHashMap<>();
    private final Map<Long, Boolean> finalizedSequences = new ConcurrentHashMap<>();
    private final AtomicLong bufferedBytes = new AtomicLong();
    private final AtomicLong pendingAiBytes = new AtomicLong();
    private final AtomicBoolean ready = new AtomicBoolean();
    private final AtomicBoolean closeRequested = new AtomicBoolean();
    private final AtomicBoolean terminated = new AtomicBoolean();
    private final AtomicBoolean handlingFailure = new AtomicBoolean();
    private final CompletableFuture<Void> closedFuture = new CompletableFuture<>();

    private volatile VoiceAiStreamClient.Connection aiConnection;

    public VoiceRelayConnection(VoiceStreamContext context, WebSocketSession publicSession,
            VoicePolicyProperties policy, Consumer<Throwable> asyncError) {
        this.context = context;
        this.publicSession = publicSession;
        this.policy = policy;
        this.asyncError = asyncError;
    }

    public VoiceStreamContext context() {
        return context;
    }

    public boolean isReady() {
        return ready.get();
    }

    public boolean isCloseRequested() {
        return closeRequested.get();
    }

    public boolean isTerminated() {
        return terminated.get();
    }

    public boolean isGracefullyClosed() {
        return closedFuture.isDone() && !closedFuture.isCompletedExceptionally();
    }

    public boolean beginFailure() {
        return !terminated.get() && handlingFailure.compareAndSet(false, true);
    }

    /**
     * AI 연결 안의 발화 번호를 재연결 이후에도 구분할 수 있는 공개 번호로 변환한다.
     * @param aiLocalSequence AI가 전달한 양의 발화 번호
     * @return 오프셋을 합한 JavaScript 안전 정수
     * @throws BusinessException 번호나 오프셋이 안전 범위를 벗어난 경우
     */
    public long globalSequence(long aiLocalSequence) {
        // FE의 정수 표현 범위와 reconnect offset을 함께 검사해 서로 다른 발화의 충돌을 막는다.
        long offset = context.sequenceOffset();
        if (aiLocalSequence < 1
                || aiLocalSequence > MAX_SAFE_UTTERANCE_SEQUENCE
                || offset < 0
                || offset > MAX_SAFE_UTTERANCE_SEQUENCE - aiLocalSequence) {
            throw new BusinessException("Voice utteranceSequence and offset must produce a positive safe integer.",
                    VoiceErrorCode.INVALID_EVENT_SCHEMA);
        }
        return offset + aiLocalSequence;
    }

    /**
     * 아직 확정되지 않은 발화의 더 최신 미리보기를 기록한다.
     * @param globalSequence 재연결 오프셋을 적용한 공개 발화 번호
     * @param revision 미리보기의 증가하는 양의 리비전
     * @return 현재 연결에서 이 미리보기를 전달할 수 있으면 true
     */
    public synchronized boolean acceptPartial(long globalSequence, long revision) {
        if (revision < 1 || finalizedSequences.containsKey(globalSequence)) {
            return false;
        }

        // 확정 여부를 먼저 차단한 뒤 앞서 중계한 리비전보다 새로운 스냅샷인지 비교한다.
        Long previous = partialRevisions.get(globalSequence);
        if (previous != null && revision <= previous) {
            return false;
        }

        partialRevisions.put(globalSequence, revision);
        return true;
    }

    public synchronized void markFinalized(long globalSequence) {
        // preview의 revision 확인과 같은 잠금을 사용해 확정 후 갱신을 차단한다.
        finalizedSequences.put(globalSequence, Boolean.TRUE);
        partialRevisions.remove(globalSequence);
    }

    /**
     * AI 소켓을 등록하고, 이미 준비됐으면 보존된 프레임을 순서대로 보낸다.
     * @param connection 이 중계가 등록 또는 폐기할 상류 소켓
     */
    public synchronized void attachAi(VoiceAiStreamClient.Connection connection) {
        // 연결 준비 중 사용자가 종료했다면 늦게 도착한 AI 소켓도 즉시 폐기한다.
        if (terminated.get() || closeRequested.get()) {
            connection.abort();
            return;
        }

        // 종료 검사 통과 후에만 소켓 소유권을 보관한다. ready가 먼저 왔으면 이 시점에 준비 큐를 비운다.
        this.aiConnection = connection;
        if (ready.get()) {
            drainPreReadyAudio();
        }
    }

    /**
     * 닫기 전 연결에 준비 상태를 표시하고, AI 소켓까지 등록됐다면 대기 프레임을 중계한다.
     */
    public synchronized void markReady() {
        if (terminated.get() || closeRequested.get()) {
            return;
        }

        // 종료 검사 뒤에 준비 상태를 표시한다. 소켓이 늦으면 attachAi가 같은 대기열을 전송한다.
        ready.set(true);
        if (aiConnection != null) {
            drainPreReadyAudio();
        }
    }

    /**
     * 오디오 프레임을 검증하고, 연결 준비에 따라 버퍼에 넣거나 즉시 송신한다.
     * @param bytes 크기 제한이 적용되는 PCM 프레임
     * @throws BusinessException 프레임이 유효하지 않거나 연결이 닫히는 중이거나 버퍼 한도를 넘는 경우
     */
    public synchronized void acceptAudio(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > policy.getMaxAudioFrameBytes()) {
            throw new BusinessException("Invalid Voice binary audio frame size.", VoiceErrorCode.INVALID_AUDIO_FRAME);
        }
        if (closeRequested.get()) {
            throw new BusinessException("Voice stream is closing.", VoiceErrorCode.STREAM_CLOSING);
        }

        // 준비가 끝나기 전에는 송신하지 않는다. 프레임 사본만 보관해 호출자가 원래 버퍼를 변경해도 영향을 받지 않게 한다.
        if (!ready.get() || aiConnection == null) {
            long next = bufferedBytes.get() + bytes.length;
            if (next > maxBufferedBytes()) {
                throw new BackpressureException(bufferedAudioMs());
            }

            preReadyAudio.add(bytes.clone());
            bufferedBytes.addAndGet(bytes.length);
            return;
        }

        // 준비가 완료된 경우에는 AI 대기 송신 바이트의 한도가 적용된다.
        sendBinaryToAi(bytes);
    }

    /**
     * 열린 AI 연결에 제어 메시지를 보낸다. 전송 중 실패는 연결의 오류 콜백으로 넘긴다.
     * @param json 이미 직렬화한 제어 이벤트
     * @throws BusinessException 연결이 없거나 종료 중인 경우
     */
    public void sendControl(String json) {
        if (terminated.get() || closeRequested.get()) {
            throw new BusinessException("Voice stream is closing.", VoiceErrorCode.STREAM_CLOSING);
        }

        VoiceAiStreamClient.Connection ai = aiConnection;
        if (ai == null) {
            throw new BusinessException("Voice AI stream is not connected.", VoiceErrorCode.AI_NOT_CONNECTED);
        }

        // 즉시 거절 조건을 먼저 처리한 뒤 비동기 송신 실패는 별도의 연결 종료 처리가 관측하게 한다.
        ai.sendText(json).whenComplete((ignored, error) -> {
            if (error != null) {
                asyncError.accept(error);
            }
        });
    }

    /**
     * 열린 공개 소켓에 이미 직렬화한 이벤트를 보낸다. 연결이 끝나면 건너뛰고 전송 예외는 오류 콜백에 전달한다.
     * @param json 공개 이벤트 한 건
     */
    public void sendPublic(String json) {
        if (terminated.get() || !publicSession.isOpen()) {
            return;
        }

        try {
            publicSession.sendMessage(new TextMessage(json));
        } catch (IOException e) {
            asyncError.accept(e);
        }
    }

    /**
     * 오디오 입력을 닫고 AI에 flush, close 순서로 요청한다. 중복 호출은 같은 완료 결과를 돌려준다.
     * @param reason 전송 가능한 종료 식별자. 형식이 맞지 않으면 REQUESTED를 사용한다.
     * @return AI 종료 확인 또는 연결 전 취소 완료를 나타내는 future
     */
    @Override
    public synchronized CompletableFuture<Void> closeGracefully(String reason) {
        if (!closeRequested.compareAndSet(false, true)) {
            return closedFuture;
        }

        VoiceAiStreamClient.Connection ai = aiConnection;
        if (ai == null) {
            // 완료 future만 끝내면 이후 attach/ready가 옛 음성을 다시 전송할 수 있다.
            markClosed();
            forceClose(CloseStatus.NORMAL);
            return closedFuture;
        }

        // Control reason은 JSON 문자열로 안전하게 보낼 수 있는 식별자로 제한한다.
        String escaped = reason != null && reason.matches("[A-Za-z0-9_-]{1,80}") ? reason : "REQUESTED";
        // flush 송신이 성공한 경우에만 close를 이어서 요청한다. 최종 완료 확인은 별도의 스트림 종료 이벤트가 맡는다.
        ai.sendText("{\"type\":\"STREAM_FLUSH\",\"reason\":\"" + escaped + "\"}")
                .thenCompose(ignored -> ai.sendText("{\"type\":\"STREAM_CLOSE\",\"reason\":\"" + escaped + "\"}"))
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        asyncError.accept(error);
                        closedFuture.completeExceptionally(error);
                        forceClose(CloseStatus.SERVER_ERROR);
                    }
                });

        return closedFuture;
    }

    public void markClosed() {
        closeRequested.set(true);
        if (!closedFuture.isDone()) {
            closedFuture.complete(null);
        }
    }

    public void markFailed(Throwable failure) {
        closeRequested.set(true);
        closedFuture.completeExceptionally(failure);
    }

    /**
     * 중계를 한 번만 종료하고 준비 큐와 두 소켓을 정리한다. 정상 종료를 확인하지 못한 future는 실패로 끝낸다.
     * @param status 공개 소켓을 닫을 때 사용할 상태
     */
    @Override
    public synchronized void forceClose(CloseStatus status) {
        if (!terminated.compareAndSet(false, true)) {
            return;
        }

        // 종료한 연결은 준비 큐를 비우고 모든 추가 송신/늦은 ready를 차단한다.
        closeRequested.set(true);
        preReadyAudio.clear();
        bufferedBytes.set(0L);

        VoiceAiStreamClient.Connection ai = aiConnection;
        if (ai != null) {
            ai.abort();
        }

        if (publicSession.isOpen()) {
            try {
                publicSession.close(status);
            } catch (IOException ignored) {
                // best effort cleanup
            }
        }
        // transport의 정상 close code만으로 Final drain 완료를 증명할 수 없다.
        // STREAM_CLOSED 확인 또는 AI 연결 전 취소만 markClosed로 먼저 성공을 확정한다.
        if (!closedFuture.isDone()) {
            closedFuture.completeExceptionally(new BusinessException(
                    "Voice stream closed before graceful completion.", VoiceErrorCode.AI_CONNECTION_CLOSED));
        }
    }

    public long bufferedAudioMs() {
        return bufferedBytes.get() / VoicePolicy.PCM_S16LE_BYTES_PER_MILLISECOND;
    }

    private void drainPreReadyAudio() {
        while (!preReadyAudio.isEmpty()) {
            byte[] bytes = preReadyAudio.removeFirst();
            bufferedBytes.addAndGet(-bytes.length);
            sendBinaryToAi(bytes);
        }
    }

    // 전송 대기량을 먼저 예약하고 한도를 통과한 프레임만 송신한다. 비동기 완료에서 예약을 반납한다.
    private void sendBinaryToAi(byte[] bytes) {
        long next = pendingAiBytes.addAndGet(bytes.length);
        if (next > maxBufferedBytes()) {
            pendingAiBytes.addAndGet(-bytes.length);
            throw new BackpressureException(
                    Math.max(1L, pendingAiBytes.get() / VoicePolicy.PCM_S16LE_BYTES_PER_MILLISECOND));
        }

        // 송신 완료나 실패를 확인한 뒤 예약한 바이트를 먼저 반납하여 이후 입력도 현재 부하를 기준으로 판정하게 한다.
        aiConnection.sendBinary(bytes).whenComplete((ignored, error) -> {
            pendingAiBytes.addAndGet(-bytes.length);
            if (error != null) {
                asyncError.accept(error);
            }
        });
    }

    private long maxBufferedBytes() {
        return Math.max(policy.getMaxAudioFrameBytes(),
                policy.getMaxRelayBufferedAudioMs() * (long) VoicePolicy.PCM_S16LE_BYTES_PER_MILLISECOND);
    }

    public static class BackpressureException extends BusinessException {
        private final long bufferedAudioMs;

        public BackpressureException(long bufferedAudioMs) {
            super("Voice relay buffer is full.", VoiceErrorCode.BACKPRESSURE);
            this.bufferedAudioMs = bufferedAudioMs;
        }

        public long getBufferedAudioMs() {
            return bufferedAudioMs;
        }
    }
}
