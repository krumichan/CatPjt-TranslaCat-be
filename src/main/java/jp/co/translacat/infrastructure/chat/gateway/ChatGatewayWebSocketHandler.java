package jp.co.translacat.infrastructure.chat.gateway;

import jp.co.translacat.global.config.LocalDrainState;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class ChatGatewayWebSocketHandler
        extends AbstractWebSocketHandler implements SubProtocolCapable, DisposableBean, LocalDrainState {
    static final String SERVICE_HEADER = "X-Chat-Service-Authorization";
    static final int MAX_BYTES = 64 * 1024;
    private final ChatGatewayUserAuthenticator users;
    private final ChatGatewayTokenIssuer tokens;
    private final Connector connector;
    private final ScheduledExecutorService scheduler;
    private final int timeoutSeconds;
    private final Map<String, Bridge> bridges = new ConcurrentHashMap<>();
    private final AtomicBoolean stopping = new AtomicBoolean();

    /**
     * 실제 CHAT 서비스 연결과 인증 기한을 관리하는 WebSocket 중계기를 만든다.
     * 상류 연결에는 서버가 발급한 자격과 브라우저에서 협상된 접속 정보만 전달한다.
     */
    public ChatGatewayWebSocketHandler(ChatGatewayProperties properties, ChatGatewayTarget target,
            ChatGatewayTokenIssuer tokens, ChatGatewayUserAuthenticator users) {
        this(properties, tokens, users, (browser, serviceToken, listener) -> {
            // 고정된 상류에 서버 자격을 설정한 다음 현재 연결의 프로토콜과 Origin을 선택적으로 전달한다.
            var builder = target.httpClient()
                                  .newWebSocketBuilder()
                                  .connectTimeout(Duration.ofSeconds(properties.getTimeoutSeconds()))
                                  .header(SERVICE_HEADER, "Bearer " + serviceToken);
            String protocol = browser.getAcceptedProtocol();
            if (protocol != null && !protocol.isBlank())
                builder.subprotocols(protocol);

            String origin = browser.getHandshakeHeaders().getOrigin();
            if (origin != null)
                builder.header("Origin", origin);
            return builder.buildAsync(target.webSocketUri(), listener);
        }, Executors.newSingleThreadScheduledExecutor(action -> {
            // 연결 기한은 별도 스레드로 감시하고 웹 서버를 종료할 때 JVM을 붙잡지 않는다.
            var thread = new Thread(action, "chat-gateway-websocket-timeouts");
            thread.setDaemon(true);
            return thread;
        }));
    }

    ChatGatewayWebSocketHandler(ChatGatewayProperties properties, ChatGatewayTokenIssuer tokens,
            ChatGatewayUserAuthenticator users, Connector connector, ScheduledExecutorService scheduler) {
        this.timeoutSeconds = properties.getTimeoutSeconds();
        this.tokens = tokens;
        this.users = users;
        this.connector = connector;
        this.scheduler = scheduler;
    }

    @Override
    public List<String> getSubProtocols() {
        return List.of("v12.stomp", "v11.stomp");
    }

    @Override
    public boolean supportsPartialMessages() {
        return true;
    }

    /**
     * 새 브라우저 세션을 인증 대기 상태로 등록한다. 첫 인증이 끝날 때까지 상류 연결을 열지 않는다.
     * @param session HTTP 업그레이드가 완료된 브라우저 세션
     * @throws Exception 허용되지 않는 연결을 종료하는 도중 브라우저 전송 계층에서 발생한 오류
     */
    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        // 브라우저가 넣은 내부 인증 헤더는 무시하는 대신 거부한다. upstream은 아직 열지 않는다.
        if (stopping.get()) {
            session.close(CloseStatus.GOING_AWAY);
            return;
        }
        if (session.getHandshakeHeaders().containsKey(SERVICE_HEADER)) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        // 먼저 세션과 버퍼 한도를 등록해야 기한 콜백이 만료된 연결을 같은 상태로 정리할 수 있다.
        session.setTextMessageSizeLimit(MAX_BYTES);
        session.setBinaryMessageSizeLimit(MAX_BYTES);
        var bridge = new Bridge(session);
        bridges.put(session.getId(), bridge);
        try {
            bridge.deadline = scheduler.schedule(
                    () -> close(bridge, CloseStatus.POLICY_VIOLATION), timeoutSeconds, TimeUnit.SECONDS);
        } catch (RuntimeException ignored) {
            close(bridge, CloseStatus.GOING_AWAY);
        }
    }

    /**
     * 브라우저 메시지 조각을 모아 첫 인증을 시작하거나 연결된 CHAT 서비스로 전달한다.
     * 초기 메시지는 상류 연결이 준비될 때까지 순서대로 보관한다. 입력 오류나 연결 실패 시 브리지를 닫는다.
     */
    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        var bridge = bridges.get(session.getId());
        if (bridge == null || bridge.closed.get())
            return;

        String authorization = null;
        try {
            synchronized (bridge.inboundLock) {
                // WebSocket fragment를 한 메시지로 모으되, 최초 STOMP와 접속 대기 buffer 모두 상한을 둔다.
                bridge.fragment.append(message.getPayload());
                if (utf8Size(bridge.fragment) > MAX_BYTES) {
                    close(bridge, CloseStatus.TOO_BIG_TO_PROCESS);
                    return;
                }
                if (!message.isLast())
                    return;
                // 마지막 조각까지 받은 메시지만 상류에 전달하거나 접속 대기 버퍼에 넣는다.
                String complete = bridge.fragment.toString();
                bridge.fragment.setLength(0);
                if (bridge.upstream != null) {
                    forward(bridge, complete);
                    return;
                }

                // 아직 연결되지 않았으면 원문을 먼저 보관한다. 완성된 첫 인증 프레임은 한 번만 처리한다.
                bridge.pending.append(complete);
                if (utf8Size(bridge.pending) > MAX_BYTES) {
                    close(bridge, CloseStatus.TOO_BIG_TO_PROCESS);
                    return;
                }
                if (bridge.authStarted)
                    return;
                authorization = connectAuthorization(bridge.pending.toString().getBytes(StandardCharsets.UTF_8));
                if (authorization == null)
                    return;
                bridge.authStarted = true;
            }

            // 원래 사용자 JWT와 현재 계정을 확인한 뒤에만 서버 전용 ingress JWT를 발급한다.
            var principal = users.authenticate(authorization);
            if (principal == null) {
                close(bridge, CloseStatus.POLICY_VIOLATION);
                return;
            }
            bridge.authorization = authorization;
            if (bridge.closed.get())
                return;
            // 인증을 마친 뒤 접속을 시작하고, 접속 등록과 종료가 겹치면 진행 중인 연결도 취소한다.
            var connecting = connector.connect(
                    session,
                    tokens.issue(principal.getId(), "chat:realtime"),
                    new UpstreamListener(bridge));
            bridge.connecting = connecting;
            if (bridge.closed.get())
                connecting.cancel(true);
            connecting.orTimeout(timeoutSeconds, TimeUnit.SECONDS).whenComplete((upstream, failure) -> {
                if (failure != null) {
                    close(bridge, CloseStatus.SERVER_ERROR);
                    return;
                }
                // 상류 연결 게시와 대기 메시지 전달을 같은 잠금으로 묶어 뒤에 온 메시지가 앞서지 않게 한다.
                synchronized (bridge.inboundLock) {
                    if (bridge.closed.get()) {
                        upstream.abort();
                        return;
                    }
                    bridge.upstream = upstream;
                    // close가 첫 closed 검사와 참조 게시 사이에서 끝난 경우도 연결을 회수한다.
                    if (bridge.closed.get()) {
                        upstream.abort();
                        return;
                    }
                    // 앞서 받은 메시지를 먼저 송신 큐에 넘긴 뒤 초기 연결 기한을 해제한다.
                    String initial = bridge.pending.toString();
                    bridge.pending.setLength(0);
                    forward(bridge, initial);
                    bridge.deadline.cancel(false);
                }
            });
        } catch (Exception ignored) {
            close(bridge, CloseStatus.POLICY_VIOLATION);
        }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        close(bridges.get(session.getId()), CloseStatus.NOT_ACCEPTABLE);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        close(bridges.get(session.getId()), CloseStatus.SERVER_ERROR);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        close(bridges.get(session.getId()), safeStatus(status.getCode()));
    }

    // 상류가 연결된 브리지의 텍스트를 수신 순서에 맞춰 큐에 넣는다. 한도 초과나 송신 실패 시 닫는다.
    private void forward(Bridge bridge, String text) {
        // java.net.http WebSocket의 동시 send를 직렬화하고 느린 upstream의 queue를 제한한다.
        int bytes = utf8Size(text);
        if (bridge.queuedBytes.addAndGet(bytes) > MAX_BYTES || bridge.queuedMessages.incrementAndGet() > 64) {
            close(bridge, CloseStatus.TOO_BIG_TO_PROCESS);
            return;
        }
        // 앞선 송신이 끝난 뒤 현재 세션을 다시 확인한다. 대기 중 폐기된 세션의 메시지는 보내지 않는다.
        synchronized (bridge.sendLock) {
            bridge.sends = bridge.sends
                                   .thenCompose(ignored -> {
                                       if (bridge.closed.get())
                                           return CompletableFuture.failedFuture(new IllegalStateException());
                                       if (!activeSession(bridge))
                                           return CompletableFuture.failedFuture(new IllegalStateException());
                                       return bridge.upstream.sendText(text, true).thenApply(sent -> (Void) null);
                                   })
                                   .orTimeout(timeoutSeconds, TimeUnit.SECONDS)
                                   .whenComplete((ignored, failure) -> {
                                       // 성공과 실패에 관계없이 이 메시지의 용량을 반납한다.
                                       bridge.queuedBytes.addAndGet(-bytes);
                                       bridge.queuedMessages.decrementAndGet();
                                       if (failure != null)
                                           close(bridge, CloseStatus.SERVER_ERROR);
                                   });
        }
    }

    // 최초 인증에 사용한 세션이 아직 유효한지 확인한다. 폐기된 세션은 브리지와 함께 닫는다.
    private boolean activeSession(Bridge bridge) {
        // 대기 중인 송신과 수신 모두 전달 직전에 검사해 logout 뒤 이어지는 frame을 차단한다.
        if (users.isSessionActive(bridge.authorization))
            return true;
        close(bridge, CloseStatus.POLICY_VIOLATION);
        return false;
    }

    // 양쪽 연결의 종료를 한 번만 시작한다. 아직 등록되지 않았거나 이미 닫힌 브리지는 건너뛴다.
    private void close(Bridge bridge, CloseStatus status) {
        if (bridge == null || !bridge.closed.compareAndSet(false, true))
            return;
        // 먼저 새 입력의 진입점을 제거하고, 초기 기한과 아직 완료되지 않은 상류 접속을 취소한다.
        bridges.remove(bridge.browser.getId(), bridge);
        if (bridge.deadline != null)
            bridge.deadline.cancel(false);
        if (bridge.connecting != null && !bridge.connecting.isDone())
            bridge.connecting.cancel(true);

        // 느린 브라우저 send가 끝나기를 기다리지 않고 upstream 정리부터 예약한다.
        // browserLock은 send끼리의 직렬화에만 쓰며, close와 공유하지 않는다.
        var upstream = bridge.upstream;
        if (upstream != null) {
            try {
                upstream.sendClose(safeStatus(status.getCode()).getCode(), "").exceptionally(failure -> {
                    upstream.abort();
                    return upstream;
                });
                scheduler.schedule(upstream::abort, 3, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                upstream.abort();
            }
        }

        // 상류 정리를 예약한 뒤 브라우저에 종료 상태를 보낸다. 상대 전송이 느려도 상류 해제가 진행된다.
        try {
            if (bridge.browser.isOpen())
                bridge.browser.close(status);
        } catch (Exception ignored) {
            // 종료 실패로 인증이나 relay를 다시 살리지 않는다.
        }
    }

    /**
     * 게이트웨이를 내릴 때 새 연결을 막고 등록된 세션을 종료한 뒤 기한 감시기를 중지한다.
     */
    @Override
    public void destroy() {
        stopping.set(true);

        // 세션 종료 중 상류 해제 작업을 예약할 수 있으므로 감시기는 브리지 정리 뒤에 닫는다.
        bridges.values().forEach(bridge -> close(bridge, CloseStatus.GOING_AWAY));
        scheduler.shutdown();
    }

    private static int utf8Size(CharSequence text) {
        return text.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    // 첫 STOMP 프레임이 완성되면 사용자 자격을 반환한다. 아직 부분 프레임이면 null, 형식 오류면 예외다.
    private static String connectAuthorization(byte[] frame) {
        // Spring StompDecoder는 TRACE에서 native Authorization을 출력하므로 이 경계에서 사용하지 않는다.
        // 첫 CONNECT/STOMP의 완료 여부와 헤더만 검사한다. 이후 frame의 업무 해석은 CHAT에 남긴다.
        int cursor = 0;
        while (cursor < frame.length && (frame[cursor] == '\r' || frame[cursor] == '\n'))
            cursor++;
        int start = cursor;
        int lineEnd = indexOf(frame, (byte) '\n', cursor);
        if (lineEnd < 0)
            return null;
        String command = line(frame, cursor, lineEnd);
        if (!command.equals("CONNECT") && !command.equals("STOMP"))
            throw new IllegalArgumentException();

        // 연결 명령을 확인한 뒤 헤더를 순서대로 읽으며 제한과 필드 유일성을 확인한다.
        cursor = lineEnd + 1;
        String authorization = null;
        int contentLength = -1;
        var names = new HashSet<String>();
        while (true) {
            lineEnd = indexOf(frame, (byte) '\n', cursor);
            if (lineEnd < 0) {
                if (frame.length - start > 8192)
                    throw new IllegalArgumentException();
                return null;
            }
            if (lineEnd - start > 8192)
                throw new IllegalArgumentException();
            String header = line(frame, cursor, lineEnd);
            cursor = lineEnd + 1;
            if (header.isEmpty())
                break;
            int colon = header.indexOf(':');
            if (colon <= 0 || names.size() >= 64)
                throw new IllegalArgumentException();
            String name = header.substring(0, colon);
            String value = header.substring(colon + 1);
            if (!names.add(name) || SERVICE_HEADER.equalsIgnoreCase(name))
                throw new IllegalArgumentException();
            if (name.equals("Authorization"))
                authorization = value;
            if (name.equals("content-length")) {
                if (!value.matches("[0-9]+"))
                    throw new IllegalArgumentException();
                contentLength = Integer.parseInt(value);
                if (contentLength > MAX_BYTES)
                    throw new IllegalArgumentException();
            }
        }

        // 헤더를 다 받은 뒤 본문 길이와 종료 위치를 확인해야 부분 인증 요청을 처리하지 않는다.
        int terminator;
        if (contentLength >= 0) {
            terminator = cursor + contentLength;
            if (terminator >= MAX_BYTES)
                throw new IllegalArgumentException();
            if (frame.length <= terminator)
                return null;
            if (frame[terminator] != 0)
                throw new IllegalArgumentException();
        } else {
            terminator = indexOf(frame, (byte) 0, cursor);
            if (terminator < 0)
                return null;
        }

        // 프레임이 완성된 뒤에만 자격 누락을 오류로 확정한다.
        if (authorization == null || authorization.isEmpty())
            throw new IllegalArgumentException();
        return authorization;
    }

    private static int indexOf(byte[] value, byte target, int from) {
        for (int index = from; index < value.length; index++) {
            if (value[index] == target)
                return index;
        }
        return -1;
    }

    private static String line(byte[] frame, int start, int end) {
        if (end > start && frame[end - 1] == '\r')
            end--;
        return new String(frame, start, end - start, StandardCharsets.UTF_8);
    }

    private static CloseStatus safeStatus(int code) {
        if ((code >= 1000 && code <= 1014 && code != 1004 && code != 1005 && code != 1006)
                || code >= 3000 && code <= 4999)
            return new CloseStatus(code);
        return CloseStatus.GOING_AWAY;
    }

    @FunctionalInterface
    interface Connector {
        CompletableFuture<WebSocket> connect(
                WebSocketSession browser, String serviceToken, WebSocket.Listener listener);
    }

    private static final class Bridge {
        final WebSocketSession browser;
        final Object inboundLock = new Object();
        final Object sendLock = new Object();
        final Object browserLock = new Object();
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicInteger queuedBytes = new AtomicInteger();
        final AtomicInteger queuedMessages = new AtomicInteger();
        final StringBuilder fragment = new StringBuilder();
        final StringBuilder pending = new StringBuilder();
        volatile WebSocket upstream;
        volatile CompletableFuture<WebSocket> connecting;
        volatile String authorization;
        ScheduledFuture<?> deadline;
        boolean authStarted;
        CompletableFuture<Void> sends = CompletableFuture.completedFuture(null);

        Bridge(WebSocketSession browser) {
            this.browser = browser;
        }
    }

    private final class UpstreamListener implements WebSocket.Listener {
        private final Bridge bridge;
        private final StringBuilder fragment = new StringBuilder();

        private UpstreamListener(Bridge bridge) {
            this.bridge = bridge;
        }

        @Override
        public void onOpen(WebSocket socket) {
            socket.request(1);
        }

        /**
         * 상류 텍스트 조각을 조립해 현재 인증이 유효한 브라우저에 완성된 메시지만 보낸다.
         * @return 이번 조각의 처리 완료를 알리는 단계. 한도 또는 전송 오류 시 브리지를 닫는다.
         */
        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            try {
                if (bridge.closed.get()) {
                    socket.abort();
                    return CompletableFuture.completedFuture(null);
                }

                // 브리지가 열려 있을 때만 조각을 쌓고 바이트 한도와 완료 여부를 검사한다.
                fragment.append(data);
                if (utf8Size(fragment) > MAX_BYTES) {
                    close(bridge, CloseStatus.TOO_BIG_TO_PROCESS);
                } else if (last) {
                    // 브라우저 송신 순서를 유지하고, 실제 전달 직전에 계정 세션을 다시 확인한다.
                    synchronized (bridge.browserLock) {
                        if (!bridge.closed.get() && activeSession(bridge)) {
                            bridge.browser.sendMessage(new TextMessage(fragment.toString()));
                        }
                    }
                    fragment.setLength(0);
                }

                // 현재 전달 단위를 마친 후 다음 조각을 요청한다.
                socket.request(1);
            } catch (Exception ignored) {
                close(bridge, CloseStatus.SERVER_ERROR);
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket socket, ByteBuffer data, boolean last) {
            close(bridge, CloseStatus.NOT_ACCEPTABLE);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int statusCode, String reason) {
            close(bridge, safeStatus(statusCode));
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket socket, Throwable error) {
            close(bridge, CloseStatus.SERVER_ERROR);
        }
    }

    @Override
    public LocalDrainState.Kind drainKind() {
        return LocalDrainState.Kind.CHAT;
    }

    @Override
    public boolean hasLocalState() {
        return !bridges.isEmpty();
    }
}
