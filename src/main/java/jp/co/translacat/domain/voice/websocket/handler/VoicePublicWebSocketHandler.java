package jp.co.translacat.domain.voice.websocket.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.voice.config.VoicePolicyProperties;
import jp.co.translacat.domain.voice.enums.VoiceAiEventType;
import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceStreamControlType;
import jp.co.translacat.domain.voice.model.VoiceStreamContext;
import jp.co.translacat.domain.voice.service.VoiceStreamCommandService;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.domain.voice.websocket.service.VoiceAiEventProcessor;
import jp.co.translacat.domain.voice.websocket.service.VoiceAiEventProcessor.ProcessedEvent;
import jp.co.translacat.domain.voice.websocket.service.VoiceAiStreamClient;
import jp.co.translacat.domain.voice.websocket.service.VoiceConnectionRegistry;
import jp.co.translacat.domain.voice.websocket.service.VoiceRelayConnection;
import jp.co.translacat.domain.voice.websocket.service.VoiceRelayConnection.BackpressureException;
import jp.co.translacat.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.dao.DataAccessException;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static jp.co.translacat.domain.voice.websocket.interceptor.VoiceWebSocketHandshakeInterceptor.*;

@Slf4j
@Component
@RequiredArgsConstructor
public class VoicePublicWebSocketHandler extends AbstractWebSocketHandler {
    private static final CloseStatus TRY_AGAIN_LATER = new CloseStatus(1013, "Voice relay overloaded");
    private static final int PUBLIC_SEND_TIME_LIMIT_MS = 5_000;
    private static final int PUBLIC_SEND_BUFFER_LIMIT_BYTES = 256 * 1024;

    private final VoiceStreamCommandService streamCommandService;
    private final VoiceAiStreamClient aiStreamClient;
    private final VoiceAiEventProcessor eventProcessor;
    private final VoiceConnectionRegistry connectionRegistry;
    private final VoicePolicyProperties policy;
    private final ObjectMapper objectMapper;

    private final Map<String, VoiceRelayConnection> connections = new ConcurrentHashMap<>();

    /**
     * 인증된 공개 세션의 Voice 상태를 열고 등록한 뒤 AI 소켓을 비동기로 연결한다.
     * @param session 핸드셰이크의 사용자, 업무 세션, 채널 속성이 있는 공개 소켓
     */
    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        Long userId = (Long) session.getAttributes().get(ATTR_USER_ID);
        String voiceSessionId = (String) session.getAttributes().get(ATTR_SESSION_ID);
        VoiceChannel channel = (VoiceChannel) session.getAttributes().get(ATTR_CHANNEL);

        if (userId == null
                || voiceSessionId == null
                || channel == null
                || !connectionRegistry.isAccountActive(userId)) {
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }

        // 인증 조건을 확인한 뒤 저장된 스트림 상태부터 연다. 업무 세션을 열 수 없으면 AI로 연결하지 않는다.
        String connectionId = session.getId();
        VoiceStreamContext context;
        try {
            context = streamCommandService.open(userId, voiceSessionId, channel, connectionId);
        } catch (RuntimeException e) {
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }

        WebSocketSession safeSession = new ConcurrentWebSocketSessionDecorator(
                session, PUBLIC_SEND_TIME_LIMIT_MS, PUBLIC_SEND_BUFFER_LIMIT_BYTES);
        VoiceRelayConnection relay =
                new VoiceRelayConnection(context, safeSession, policy, error -> onAsyncError(connectionId, error));

        // 이벤트와 오류 콜백이 먼저 도착해도 중계 상태를 조회할 수 있게 AI 연결보다 먼저 등록한다.
        connections.put(connectionId, relay);
        connectionRegistry.register(voiceSessionId, connectionId, relay);

        aiStreamClient
                .connect(
                        context,
                        text -> onAiText(connectionId, text),
                        error -> onAsyncError(connectionId, error),
                        () -> onAiClosed(connectionId))
                .whenComplete((ai, error) -> {
                    if (error != null) {
                        onAsyncError(connectionId, error);
                        return;
                    }

                    // AI 연결이 늦게 성공해도 현재 공개 중계가 닫혔다면 소켓을 폐기한다. 살아 있는 연결만 준비 기한을 감시한다.
                    VoiceRelayConnection current = connections.get(connectionId);
                    if (current == null || current.isTerminated()) {
                        ai.abort();
                        return;
                    }

                    current.attachAi(ai);
                    scheduleReadyTimeout(connectionId);
                });
    }

    /**
     * 공개 소켓의 음성 프레임을 등록된 AI 중계에 전달한다. 큐 포화와 유효하지 않은 입력은 각각 오류로 알리고 연결을 닫는다.
     * @param session 인증과 중계 등록이 완료된 공개 소켓
     * @param message 현재 프레임의 바이너리 데이터
     */
    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        VoiceRelayConnection relay = connections.get(session.getId());
        if (relay == null) {
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }

        // 중계가 있는지 확인 후 버퍼의 남은 음성 데이터만 전달한다.
        ByteBuffer payload = message.getPayload();
        byte[] bytes = new byte[payload.remaining()];
        payload.get(bytes);

        try {
            relay.acceptAudio(bytes);
        } catch (BackpressureException e) {
            // 접속 종료 전에 재시도 판단에 필요한 포화 상태를 저장하고 클라이언트에 알린다.
            streamCommandService.markBackpressured(relay.context());
            relay.sendPublic(backpressureEvent(relay, e.getBufferedAudioMs()));
            relay.forceClose(TRY_AGAIN_LATER);
        } catch (BusinessException e) {
            relay.sendPublic(gatewayErrorEvent(relay, e.getErrorCode(), false));
            relay.forceClose(CloseStatus.POLICY_VIOLATION);
        }
    }

    /**
     * 공개 소켓의 flush·close 제어를 해석해 현재 중계에 전달한다. 알려지지 않은 명령은 정책 오류로 소켓을 닫는다.
     * @param session 등록된 공개 소켓
     * @param message JSON 제어 프레임
     */
    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        VoiceRelayConnection relay = connections.get(session.getId());
        if (relay == null) {
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }

        try {
            JsonNode control = objectMapper.readTree(message.getPayload());
            VoiceStreamControlType type = parseControlType(control.path("type").asText());

            // 허용한 제어 종류를 판별한 뒤 flush는 전달하고 close는 끝까지 비우는 종료 시퀀스를 요청한다.
            switch (type) {
                case STREAM_FLUSH -> relay.sendControl(message.getPayload());
                case STREAM_CLOSE -> relay.closeGracefully(control.path("reason").asText("REQUESTED"));
            }
        } catch (BusinessException e) {
            relay.sendPublic(gatewayErrorEvent(relay, e.getErrorCode(), false));
            relay.forceClose(CloseStatus.POLICY_VIOLATION);
        } catch (Exception e) {
            relay.sendPublic(gatewayErrorEvent(relay, VoiceErrorCode.INVALID_CONTROL, false));
            relay.forceClose(CloseStatus.POLICY_VIOLATION);
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        onAsyncError(session.getId(), exception);
    }

    /**
     * 브라우저 연결 종료를 DB의 오류 또는 연결 해제로 남긴 뒤 중계 등록과 소켓 자원을 정리한다.
     * @param session 종료된 공개 소켓
     * @param status 공개 소켓에서 전달받은 종료 상태
     */
    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        VoiceRelayConnection relay = connections.get(session.getId());
        if (relay == null) {
            return;
        }

        // DB 결과를 먼저 기록한다. registry를 먼저 제거하면 후속 complete HTTP가
        // 실패한 closeFuture와 아직 저장되지 않은 ERROR를 모두 놓칠 수 있다.
        try {
            if ((relay.isCloseRequested() || relay.isReady()) && !relay.isGracefullyClosed()) {
                streamCommandService.markError(relay.context());
            } else {
                streamCommandService.markDisconnected(relay.context());
            }
        } catch (RuntimeException ignored) {
            // Stale-session cleanup is the final DB safety net.
        }

        // 저장 시도 뒤 동일한 중계만 등록에서 제거하고 상류까지 정리한다.
        connections.remove(session.getId(), relay);
        connectionRegistry.remove(relay.context().sessionId(), session.getId());
        relay.forceClose(status);
    }

    private VoiceStreamControlType parseControlType(String type) {
        try {
            return VoiceStreamControlType.valueOf(type);
        } catch (IllegalArgumentException e) {
            throw new BusinessException("Unsupported Voice control frame.", VoiceErrorCode.INVALID_CONTROL);
        }
    }

    // 아직 활성인 소유 연결에 AI 이벤트를 검증·중계한다. 종료 확인이나 사용 한도에 따라 연결 상태도 처리한다.
    private void onAiText(String connectionId, String rawJson) {
        VoiceRelayConnection relay = connections.get(connectionId);
        if (relay == null || relay.isTerminated()) {
            return;
        }

        // 탈퇴 계정에는 새 partial 본문도 전달하지 않는다. 인스턴스 간 철회는 공통 DB 상태를 확인한다.
        if (!connectionRegistry.isAccountActive(relay.context().userId())) {
            relay.forceClose(CloseStatus.POLICY_VIOLATION);
            return;
        }

        try {
            ProcessedEvent processed = eventProcessor.process(relay, rawJson);
            if (processed.suppressed()) {
                return;
            }

            if (processed.type() == VoiceAiEventType.STREAM_READY) {
                relay.markReady();
            }

            // 준비 이벤트는 중계 상태에 먼저 반영한 뒤 이벤트를 공개한다. 닫기와 한도 처리는 공유된 결과를 보낸 다음 처리한다.
            relay.sendPublic(processed.publicJson());

            if (processed.streamClosed()) {
                relay.markClosed();
                relay.forceClose(CloseStatus.NORMAL);
                return;
            }

            if (processed.usageLimitReached()) {
                relay.closeGracefully("USAGE_LIMIT");
            }
        } catch (RuntimeException e) {
            onAsyncError(connectionId, e);
        }
    }

    // 이미 닫힌 공개 중계는 건너뛰고, 확인 이벤트를 받기 전에 AI 소켓이 닫히면 비동기 연결 오류로 처리한다.
    private void onAiClosed(String connectionId) {
        VoiceRelayConnection relay = connections.get(connectionId);
        if (relay == null || relay.isTerminated()) {
            return;
        }

        // 종료 요청을 보냈다는 사실만으로 미완료 Final 처리까지 성공했다고 판단하지 않는다.
        // 정상 종료는 STREAM_CLOSED 이벤트 처리에서 이미 확정되고 소켓도 닫힌다.
        onAsyncError(connectionId,
                new BusinessException("Voice AI WebSocket closed before STREAM_CLOSED acknowledgement.",
                        VoiceErrorCode.AI_CONNECTION_CLOSED));
    }

    // 한 연결의 첫 실패를 분류해 HTTP 대기자와 소켓에 알리고 채널 상태 및 연결을 정리한다.
    private void onAsyncError(String connectionId, Throwable error) {
        VoiceRelayConnection relay = connections.get(connectionId);
        // 오류 알림 전송도 실패할 수 있으므로 같은 연결의 오류 처리는 한 번만 수행한다.
        if (relay == null || !relay.beginFailure()) {
            return;
        }

        // 비동기 wrapper 안의 도메인 오류 코드를 보존해 timeout/계약/연결 오류를 구분한다.
        Throwable cause = unwrapAsyncError(error);
        String code = cause instanceof BusinessException business && business.getErrorCode() != null
                        && !business.getErrorCode().isBlank()
                ? business.getErrorCode()
                : cause instanceof DataAccessException ? VoiceErrorCode.BE_INTERNAL_ERROR
                                                       : VoiceErrorCode.AI_CONNECTION_FAILED;
        boolean retryable = isRetryableStreamError(code);

        // 같은 연결의 종료를 기다리는 HTTP 요청에도 WS 이벤트와 동일한 원인을 전달한다.
        relay.markFailed(cause instanceof DataAccessException
                        ? new BusinessException("Failed to persist Voice results.", code)
                        : cause);

        log.warn("Voice stream failed session={} channel={} code={} errorType={}", relay.context().sessionId(),
                relay.context().channel(), code, cause.getClass().getSimpleName());

        // 실패 원인을 공유한 뒤 DB에 오류를 남긴다. DB 상태 기록이 실패해도 원래 오류 알림과 연결 정리는 진행한다.
        try {
            streamCommandService.markError(relay.context());
        } catch (RuntimeException ignored) {
            // Preserve the original stream failure.
        }

        try {
            relay.sendPublic(gatewayErrorEvent(relay, code, retryable));
        } finally {
            relay.forceClose(CloseStatus.SERVER_ERROR);
        }
    }

    // 완료 future가 감싼 예외를 원래 실패 분류에 사용할 수 있도록 풀어 반환한다.
    private Throwable unwrapAsyncError(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    private boolean isRetryableStreamError(String code) {
        // 저장/내부 오류는 같은 입력을 재연결로 반복해도 복구되지 않으므로 자동 재접속하지 않는다.
        return VoiceErrorCode.AI_CONNECTION_FAILED.equals(code) || VoiceErrorCode.AI_CONNECTION_CLOSED.equals(code)
                || VoiceErrorCode.AI_READY_TIMEOUT.equals(code) || VoiceErrorCode.AI_CIRCUIT_OPEN.equals(code);
    }

    private void scheduleReadyTimeout(String connectionId) {
        CompletableFuture.delayedExecutor(policy.getAiConnectTimeoutMs(), TimeUnit.MILLISECONDS).execute(() -> {
            VoiceRelayConnection relay = connections.get(connectionId);
            if (relay != null && !relay.isCloseRequested() && !relay.isReady()) {
                onAsyncError(connectionId,
                        new BusinessException("Voice AI STREAM_READY timeout.", VoiceErrorCode.AI_READY_TIMEOUT));
            }
        });
    }

    // 공개 큐 포화 이벤트를 구성한다. 직렬화 실패 시 최소 오류 코드를 담은 JSON을 반환한다.
    private String backpressureEvent(VoiceRelayConnection relay, long bufferedAudioMs) {
        try {
            var root = objectMapper.createObjectNode();
            root.put("type", "BACKPRESSURE");
            root.put("eventId", UUID.randomUUID().toString());
            root.put("sessionId", relay.context().sessionId());
            root.put("channel", relay.context().channel().name());
            root.put("bufferedAudioMs", bufferedAudioMs);
            root.put("retryAfterMs", 500);

            var error = root.putObject("error");
            error.put("code", VoiceErrorCode.BE_BACKPRESSURE);
            error.put("stage", "STREAM");
            error.put("message", "Voice relay buffer is full.");
            error.put("retryable", true);

            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            return "{\"type\":\"VOICE_PIPELINE_FAILED\","
                    + "\"error\":{\"code\":\"VOICE_BE_BACKPRESSURE\","
                    + "\"retryable\":true}}";
        }
    }

    // 공개 게이트웨이 오류와 재접속 가능 표시를 구성한다. 직렬화가 실패하면 기본 내부 오류 JSON을 반환한다.
    private String gatewayErrorEvent(VoiceRelayConnection relay, String code, boolean retryable) {
        try {
            var root = objectMapper.createObjectNode();
            root.put("type", "VOICE_PIPELINE_FAILED");
            root.put("eventId", UUID.randomUUID().toString());
            root.put("sessionId", relay.context().sessionId());
            root.put("channel", relay.context().channel().name());

            var error = root.putObject("error");
            error.put("code", code == null || code.isBlank() ? VoiceErrorCode.BE_INTERNAL_ERROR : code);
            error.put("stage", "STREAM");
            error.put("message", "Voice Gateway stream error.");
            error.put("retryable", retryable);

            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            return "{\"type\":\"VOICE_PIPELINE_FAILED\","
                    + "\"error\":{\"code\":\"VOICE_BE_INTERNAL_ERROR\","
                    + "\"stage\":\"STREAM\",\"retryable\":false}}";
        }
    }

    private void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            if (session.isOpen()) {
                session.close(status);
            }
        } catch (Exception ignored) {
            // no-op
        }
    }
}
