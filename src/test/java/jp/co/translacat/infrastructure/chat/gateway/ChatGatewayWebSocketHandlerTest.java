package jp.co.translacat.infrastructure.chat.gateway;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jp.co.translacat.global.security.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatGatewayWebSocketHandlerTest {
    private static final String CONNECT = "CONNECT\naccept-version:1.2\nAuthorization:Bearer synthetic-access\n\n\0";
    private ChatGatewayProperties properties;
    private ChatGatewayUserAuthenticator users;
    private ChatGatewayTokenIssuer tokens;
    private WebSocketSession browser;
    private WebSocket upstream;
    private ChatGatewayWebSocketHandler handler;
    private CompletableFuture<WebSocket> connecting;
    private final AtomicReference<WebSocket.Listener> listener = new AtomicReference<>();
    private final AtomicReference<String> serviceToken = new AtomicReference<>();
    private final List<Runnable> timers = new ArrayList<>();
    private final AtomicBoolean open = new AtomicBoolean(true);
    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> deadline;
    private HttpHeaders headers;

    // 상류 접속, 브라우저 열림 상태와 초기 연결 기한을 제어할 수 있는 대역을 매 케이스마다 준비한다.
    @BeforeEach
    void prepare() throws Exception {
        // 준비 — 제어 가능한 연결 future와 scheduler로 race/timeout을 실제 시간 대기 없이 검사한다.
        properties = new ChatGatewayProperties();
        users = mock(ChatGatewayUserAuthenticator.class);
        tokens = mock(ChatGatewayTokenIssuer.class);
        browser = mock(WebSocketSession.class);
        upstream = mock(WebSocket.class);
        headers = new HttpHeaders();
        when(browser.getHandshakeHeaders()).thenReturn(headers);
        when(browser.getId()).thenReturn("synthetic-session");
        when(browser.isOpen()).thenAnswer(ignored -> open.get());
        doAnswer(ignored -> {
            open.set(false);
            return null;
        }).when(browser).close(any(CloseStatus.class));
        when(upstream.sendText(any(), anyBoolean())).thenReturn(CompletableFuture.completedFuture(upstream));
        when(upstream.sendClose(anyInt(), anyString())).thenReturn(CompletableFuture.completedFuture(upstream));

        // 전송 대역을 먼저 준비한 뒤 정상 사용자 자격을 등록한다. 개별 케이스는 이 응답을 덮어쓴다.
        var principal = mock(UserPrincipal.class);
        when(principal.getId()).thenReturn(73L);
        when(users.authenticate("Bearer synthetic-access")).thenReturn(principal);
        when(users.isSessionActive("Bearer synthetic-access")).thenReturn(true);
        when(tokens.issue(73, "chat:realtime")).thenReturn("synthetic-service-token");

        // 연결 완료와 기한 실행을 테스트가 원하는 순서로 재현할 수 있게 제어권을 보관한다.
        connecting = new CompletableFuture<>();
        scheduler = mock(ScheduledExecutorService.class);
        deadline = mock(ScheduledFuture.class);
        doAnswer(call -> {
            timers.add(call.getArgument(0));
            return deadline;
        })
                .when(scheduler).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
        handler = new ChatGatewayWebSocketHandler(properties, tokens, users, (session, token, callback) -> {
            serviceToken.set(token);
            listener.set(callback);
            return connecting;
        }, scheduler);

        // 모든 대역을 연결한 후 최초 브라우저 접속을 등록해 초깃값을 만든다.
        handler.afterConnectionEstablished(browser);
    }

    @AfterEach
    void cleanup() {
        handler.destroy();
    }

    // 상류 접속을 기다리는 동안 사용자 세션이 폐기되면 대기하던 인증 프레임도 상류에 전달되지 않아야 한다.
    @Test
    void revoked_session_blocks_pending_connect_and_does_not_forward_credentials() throws Exception {
        // 준비: CONNECT 인증 뒤 upstream 연결이 완료되기 전에 현재 세션이 폐기된다.
        handler.handleMessage(browser, new TextMessage(CONNECT));
        when(users.isSessionActive("Bearer synthetic-access")).thenReturn(false);

        // 세션 폐기 이후에 상류 접속을 완료해 큐를 비우기 직전의 검사를 실행한다.
        connecting.complete(upstream);

        // 검증: 대기 중인 CONNECT를 전달하지 않고 연결을 닫는다.
        verify(upstream, never()).sendText(any(), anyBoolean());
        verify(browser).close(CloseStatus.POLICY_VIOLATION);
    }

    // 연결된 브라우저라도 사용자 세션이 폐기된 뒤 보낸 메시지는 상류로 전달할 수 없어야 한다.
    @Test
    void revoked_session_cannot_send_on_an_already_connected_socket() throws Exception {
        // 준비
        handler.handleMessage(browser, new TextMessage(CONNECT));
        connecting.complete(upstream);
        clearInvocations(upstream);
        when(users.isSessionActive("Bearer synthetic-access")).thenReturn(false);

        // 초기 연결 송신을 별도로 제외한 뒤 폐기된 세션에서 전달을 시도한다.
        handler.handleMessage(browser, new TextMessage("SEND\ndestination:/app/chat/rooms/1/messages\n\n{}\0"));

        // 검증: logout 이후의 업무 frame은 CHAT으로 전달되지 않는다.
        verify(upstream, never()).sendText(any(), anyBoolean());
        verify(browser).close(CloseStatus.POLICY_VIOLATION);
    }

    // 연결 후 세션을 폐기하면 상류에서 받은 메시지를 브라우저가 읽을 수 없어야 한다.
    @Test
    void revoked_session_cannot_receive_on_an_already_connected_socket() throws Exception {
        // 준비
        handler.handleMessage(browser, new TextMessage(CONNECT));
        connecting.complete(upstream);
        when(users.isSessionActive("Bearer synthetic-access")).thenReturn(false);

        // 상류 메시지를 모두 수신한 뒤에도 전달 직전 세션 확인이 수행되는지 검사한다.
        listener.get().onText(upstream, "MESSAGE\n\nprivate-message\0", true);

        // 검증: logout 이후의 수신 frame도 앱에 전달되지 않는다.
        verify(browser, never()).sendMessage(any());
        verify(browser).close(CloseStatus.POLICY_VIOLATION);
    }

    // 여러 조각으로 받은 CONNECT가 한 번만 인증되고, 상류 연결 시 원문과 대기 메시지가 원래 순서대로 전달되는지 확인한다.
    @Test
    void fragmented_connect_authenticates_once_then_forwards_original_frame_and_pending_messages() throws Exception {
        // 불완전한 조각을 먼저 보내 인증이 대기하는지 본 뒤 마지막 조각과 후속 구독을 보낸다.
        handler.handleMessage(browser, new TextMessage(CONNECT.substring(0, 15), false));
        verifyNoInteractions(users);
        handler.handleMessage(browser, new TextMessage(CONNECT.substring(15), true));
        handler.handleMessage(browser, new TextMessage("SUBSCRIBE\nid:sub\ndestination:/topic/chat/rooms/1\n\n\0"));
        connecting.complete(upstream);

        // 검증 — 아직 CHAT 사용자/방 인가를 대신하지 않으며 원본 STOMP를 변경하지 않는다.
        verify(users, times(1)).authenticate("Bearer synthetic-access");
        verify(tokens).issue(73, "chat:realtime");
        assertEquals("synthetic-service-token", serviceToken.get());
        verify(upstream).sendText(CONNECT + "SUBSCRIBE\nid:sub\ndestination:/topic/chat/rooms/1\n\n\0", true);
        verify(deadline).cancel(false);
        assertTrue(open.get());
    }

    // 첫 STOMP 요청이 서로 다른 WebSocket 메시지에 걸쳐 있어도 완성되면 한 번만 인증해야 한다.
    @Test
    void connect_may_span_multiple_websocket_messages() throws Exception {
        // 첫 메시지만으로는 인증할 수 없다. 두 번째 메시지를 받고 연결을 완료할 때까지 송신을 보류한다.
        handler.handleMessage(browser, new TextMessage(CONNECT.substring(0, 15)));
        verifyNoInteractions(users);
        handler.handleMessage(browser, new TextMessage(CONNECT.substring(15)));
        connecting.complete(upstream);

        // 검증
        verify(upstream).sendText(CONNECT, true);
        verify(users, times(1)).authenticate(anyString());
    }

    // 지원하는 STOMP 명령과 개행 변형을 인증한 뒤 받은 접속 메시지를 원래 형식 그대로 보낸다.
    @ParameterizedTest
    @ValueSource(strings = {
            "STOMP\r\naccept-version:1.2\r\nAuthorization:Bearer synthetic-access\r\n\r\n\0",
            "\n\r\nCONNECT\nAuthorization:Bearer synthetic-access\n\n\0",
            "CONNECT\nAuthorization:Bearer synthetic-access\ncontent-length:3\n\nabc\0"
    })
    void supported_connect_preludes_preserve_wire_text(String frame) throws Exception {
        // 케이스별 원문을 중계기에 전달한 다음 상류 연결을 완료해 대기 중이던 원문을 확인한다.
        handler.handleMessage(browser, new TextMessage(frame));
        connecting.complete(upstream);

        // 검증
        verify(users).authenticate("Bearer synthetic-access");
        verify(upstream).sendText(frame, true);
    }

    // 본문 길이가 지정된 첫 STOMP 메시지는 모든 바이트와 끝 표시가 들어올 때까지 인증을 보류해야 한다.
    @Test
    void declared_body_must_complete_before_authentication() throws Exception {
        // 준비
        String prefix = "CONNECT\nAuthorization:Bearer synthetic-access\ncontent-length:3\n\nab";

        // 본문 일부에서 인증이 시작되지 않음을 확인한 뒤 남은 바이트를 전달한다.
        handler.handleMessage(browser, new TextMessage(prefix));
        verifyNoInteractions(users);
        handler.handleMessage(browser, new TextMessage("c\0"));
        connecting.complete(upstream);

        // 검증
        verify(upstream).sendText(prefix + "c\0", true);
    }

    // 정상 접속을 처리하는 동안 STOMP TRACE 로그에 사용자 자격이 포함되지 않는지 확인한다.
    @Test
    void connect_credentials_do_not_enter_spring_decoder_trace_logging() throws Exception {
        // 준비 — 기존 Spring decoder를 쓰면 native header 전체가 TRACE에 기록되는 회귀다.
        Logger logger = (Logger) LoggerFactory.getLogger("org.springframework.messaging.simp.stomp.StompDecoder");
        Level original = logger.getLevel();
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        logger.setLevel(Level.TRACE);
        try {
            // 실행
            handler.handleMessage(browser, new TextMessage(CONNECT));
            connecting.complete(upstream);

            // 검증
            assertTrue(
                    capture.list.stream().noneMatch(event -> event.getFormattedMessage().contains("synthetic-access")));
            verify(users).authenticate("Bearer synthetic-access");
        } finally {
            // 실패한 검증이 다른 테스트에 영향을 주지 않도록 로거 수준과 수집기를 복원한다.
            logger.setLevel(original);
            logger.detachAppender(capture);
            capture.stop();
        }
    }

    // 첫 프레임이 연결 계약을 위반하면 상류 연결이나 서버 자격 발급을 시작하기 전에 브라우저를 닫아야 한다.
    @ParameterizedTest
    @ValueSource(strings = {
            "SEND\ndestination:/app/chat/rooms/1/messages\n\n{}\0",
            "CONNECT\naccept-version:1.2\n\n\0",
            "CONNECT\nAuthorization:Bearer synthetic-access\nAuthorization:Bearer other\n\n\0",
            "CONNECT\nAuthorization:Bearer synthetic-access\nX-Chat-Service-Authorization:forged\n\n\0",
            "CONNECT\nAuthorization:Bearer synthetic-access\ncontent-length:-1\n\n\0",
            "CONNECT\nAuthorization:Bearer synthetic-access\ncontent-length:1\n\nabc\0",
            "CONNECT\nAuthorization:Bearer synthetic-access\ncontent-length:999999999999999999\n\n\0",
            "INVALID\n\n\0"
    })
    void invalid_first_frame_never_opens_upstream(String frame) throws Exception {
        // 입력별로 첫 프레임을 한 번 처리하고 종료 상태와 상류 부작용을 함께 확인한다.
        handler.handleMessage(browser, new TextMessage(frame));

        // 검증
        verify(browser).close(CloseStatus.POLICY_VIOLATION);
        verifyNoInteractions(tokens);
        assertNull(listener.get());
    }

    // 연결 프레임이 완성돼도 현재 사용자 검증에 실패하면 게이트웨이 자격을 발급하지 않아야 한다.
    @Test
    void invalid_current_user_is_denied_without_issuing_service_credential() throws Exception {
        // 프레임은 정상으로 유지하고 사용자 검증 결과만 거부로 고정한다.
        when(users.authenticate(anyString())).thenReturn(null);

        // 실행
        handler.handleMessage(browser, new TextMessage(CONNECT));

        // 검증
        verify(browser).close(CloseStatus.POLICY_VIOLATION);
        verifyNoInteractions(tokens);
        assertNull(listener.get());
    }

    // 첫 프레임이 완성되지 않은 채 기한이 지나면 사용자 검증을 시작하지 않고 브라우저를 닫는다.
    @Test
    void incomplete_connect_deadline_closes_without_authentication() throws Exception {
        // 실행
        handler.handleMessage(browser, new TextMessage("CONNECT\nAuthorization:"));
        // 조각이 대기 중일 때 초기 인증 타이머를 직접 실행한다.
        timers.getFirst().run();

        // 검증
        verify(browser).close(CloseStatus.POLICY_VIOLATION);
        verifyNoInteractions(users, tokens);
    }

    // 사용자 조회 도중 접속 기한이 끝난 경우 뒤늦게 조회가 성공해도 상류에 연결되지 않아야 한다.
    @Test
    void timeout_during_current_user_lookup_rejects_late_authentication_success() throws Exception {
        // 준비 — 동기 계정 조회 자체의 취소를 주장하지 않는다. 늦은 성공이 upstream을 열지 못해야 한다.
        var principal = mock(UserPrincipal.class);
        when(principal.getId()).thenReturn(73L);
        when(users.authenticate(anyString())).thenAnswer(ignored -> {
            // 계정 조회가 결과를 돌려주기 전에 접속 기한을 강제로 만료시킨다.
            timers.getFirst().run();
            return principal;
        });

        // 실행
        handler.handleMessage(browser, new TextMessage(CONNECT));

        // 검증
        verify(browser).close(CloseStatus.POLICY_VIOLATION);
        verifyNoInteractions(tokens);
        assertNull(listener.get());
    }

    // 종료 중에는 인증 대기 세션을 정리하고 새 브라우저 업그레이드도 종료한다.
    @Test
    void shutdown_denies_new_browser_connections_and_closes_pending_authentication() throws Exception {
        // 실행
        handler.destroy();
        // 기존 브리지가 닫힌 다음 새로운 열림 상태를 흉내 내 종료 중 재접속의 동작을 확인한다.
        open.set(true);
        handler.afterConnectionEstablished(browser);

        // 검증
        verify(browser, times(2)).close(CloseStatus.GOING_AWAY);
        verify(scheduler).shutdown();
        verifyNoInteractions(users, tokens);
    }

    // 브라우저 종료 뒤 상류 연결이 완료될 때 대기 프레임을 보내지 않고 새 연결을 회수한다.
    @Test
    void late_upstream_after_browser_close_is_aborted() throws Exception {
        // 준비 — connect의 취소가 이미 늦은 경합을 재현한다.
        connecting = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return false;
            }
        };
        handler.handleMessage(browser, new TextMessage(CONNECT));

        // 실행
        handler.afterConnectionClosed(browser, CloseStatus.NORMAL);
        // 브라우저를 먼저 닫은 뒤 취소되지 않았던 접속 결과를 의도적으로 늦게 전달한다.
        connecting.complete(upstream);

        // 검증
        verify(upstream).abort();
        verify(upstream, never()).sendText(any(), anyBoolean());
    }

    // 상류 접속 실패 시 게이트웨이는 대기 데이터를 보내지 않고 브라우저에 일반 서비스 오류를 보낸다.
    @Test
    void upstream_connection_failure_closes_and_does_not_send_pending_data() throws Exception {
        // 실행
        handler.handleMessage(browser, new TextMessage(CONNECT));
        // 접속 시작 뒤 예외로 완료해 대기 버퍼가 송신되지 않는 경로를 시험한다.
        connecting.completeExceptionally(new IllegalStateException("synthetic-private-diagnostic"));

        // 검증
        verify(browser).close(CloseStatus.SERVER_ERROR);
        verify(upstream, never()).sendText(any(), anyBoolean());
    }

    // 첫 조각이 허용 크기를 넘으면 계정 조회나 서비스 자격 발급 없이 크기 오류로 닫는다.
    @Test
    void oversized_connect_is_rejected_before_user_lookup() throws Exception {
        // 허용 크기를 한 바이트 넘긴 조각으로 인증보다 크기 검사가 먼저 적용되는지 확인한다.
        handler.handleMessage(browser, new TextMessage("a".repeat(ChatGatewayWebSocketHandler.MAX_BYTES + 1)));

        // 검증
        verify(browser).close(CloseStatus.TOO_BIG_TO_PROCESS);
        verifyNoInteractions(users, tokens);
    }

    // 상류 접속 중에는 이미 받은 인증 프레임까지 대기 용량에 포함되고, 한도 초과 시 접속 요청을 취소한다.
    @Test
    void pending_messages_are_bounded_while_upstream_is_connecting() throws Exception {
        // 준비
        handler.handleMessage(browser, new TextMessage(CONNECT));

        // 첫 프레임이 버퍼에 남은 상태에서 추가 요청을 보내 총 대기 용량을 넘긴다.
        handler.handleMessage(browser, new TextMessage("a".repeat(ChatGatewayWebSocketHandler.MAX_BYTES)));

        // 검증
        verify(browser).close(CloseStatus.TOO_BIG_TO_PROCESS);
        assertTrue(connecting.isCancelled());
    }

    // 양쪽 WebSocket에서 조각난 텍스트가 유니코드와 메시지 경계를 유지하는지 확인한다.
    @Test
    void browser_fragments_preserve_unicode_and_upstream_fragments_are_reassembled() throws Exception {
        // 준비
        handler.handleMessage(browser, new TextMessage(CONNECT));
        connecting.complete(upstream);

        // 실행
        handler.handleMessage(browser, new TextMessage("SEND\n\n\uD83D", false));
        handler.handleMessage(browser, new TextMessage("\uDE00\0", true));

        // 반대 방향으로도 두 조각을 넣고 완성된 텍스트 한 건만 브라우저에 도착하는지 확인한다.
        listener.get().onText(upstream, "MESS", false);
        listener.get().onText(upstream, "AGE\n\nsynthetic\0", true);

        // 검증
        verify(upstream).sendText("SEND\n\n😀\0", true);
        var delivered = ArgumentCaptor.forClass(TextMessage.class);
        verify(browser).sendMessage(delivered.capture());
        assertEquals("MESSAGE\n\nsynthetic\0", delivered.getValue().getPayload());
    }

    // 전송이 완료되지 않으면 본문이 비어 있어도 메시지 개수 상한으로 대기 큐가 제한된다.
    @Test
    void slow_upstream_queue_is_bounded_even_for_empty_messages() throws Exception {
        // 준비
        when(upstream.sendText(any(), anyBoolean())).thenReturn(new CompletableFuture<>());
        handler.handleMessage(browser, new TextMessage(CONNECT));
        connecting.complete(upstream);

        // 첫 송신을 대기시킨 다음 빈 메시지만 쌓아 바이트 상한과 독립적인 개수 제한을 확인한다.
        for (int index = 0; index < 64; index++) handler.handleMessage(browser, new TextMessage(""));

        // 검증
        verify(browser).close(CloseStatus.TOO_BIG_TO_PROCESS);
        verify(upstream, times(1)).sendText(any(), anyBoolean());
    }

    // 접속 직후 첫 상류 송신이 실패하면 브라우저와 상류 모두 같은 일반 오류로 종료한다.
    @Test
    void upstream_send_failure_ends_both_sides() throws Exception {
        // 준비
        when(upstream.sendText(any(), anyBoolean())).thenReturn(
                CompletableFuture.failedFuture(new IllegalStateException()));

        // 실행
        handler.handleMessage(browser, new TextMessage(CONNECT));
        // 접속은 성공시켜 대기하던 첫 송신이 실패하도록 만든다.
        connecting.complete(upstream);

        // 검증
        verify(browser).close(CloseStatus.SERVER_ERROR);
        verify(upstream).sendClose(CloseStatus.SERVER_ERROR.getCode(), "");
    }

    // 브라우저가 바이너리 프레임을 보내면 인증이나 상류 전달 없이 타입 오류로 닫는다.
    @Test
    void browser_binary_and_upstream_binary_are_not_forwarded() throws Exception {
        // 아직 인증하지 않은 브라우저에서 바이너리 메시지를 보내 입구의 프레임 타입 정책을 확인한다.
        handler.handleMessage(browser, new BinaryMessage(new byte[]{1}));

        // 검증
        verify(browser).close(CloseStatus.NOT_ACCEPTABLE);
        verifyNoInteractions(users);
    }

    // 정상 인증·연결 이후 상류에서 받은 바이너리도 브라우저에 전달하지 않고 연결을 닫는다.
    @Test
    void upstream_binary_closes_an_established_connection() throws Exception {
        // 준비
        handler.handleMessage(browser, new TextMessage(CONNECT));
        connecting.complete(upstream);

        // 연결 인증을 마친 뒤 상류 수신 콜백으로 바이너리 한 프레임을 전달한다.
        listener.get().onBinary(upstream, ByteBuffer.wrap(new byte[]{1}), true);

        // 검증
        verify(browser).close(CloseStatus.NOT_ACCEPTABLE);
    }

    // 상류 종료 사유의 본문을 전달하지 않고, 종료 시간 제한에 따라 최종 상류 해제가 예약되는지 검증한다.
    @Test
    void upstream_close_discards_private_reason_and_browser_close_bounds_cleanup() throws Exception {
        // 준비
        handler.handleMessage(browser, new TextMessage(CONNECT));
        connecting.complete(upstream);

        // 실행
        listener.get().onClose(upstream, 1000, "synthetic-private-reason");
        // 상류 종료가 브라우저에 반영된 뒤 예약된 해제 기한을 직접 실행한다.
        timers.getLast().run();

        // 검증
        verify(browser).close(CloseStatus.NORMAL);
        verify(upstream).sendClose(1000, "");
        verify(upstream).abort();
    }

    // 브라우저 송신 대역이 반환하지 않아도 연결 종료와 서버 종료가 상류 해제를 계속 진행해야 한다.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void blocked_browser_send_does_not_hold_connection_close_or_shutdown(boolean shutdown) throws Exception {
        // 준비 — native 송신만 대기시켜 gateway의 자체 lock에 의한 종료 정체를 재현한다.
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(ignored -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(browser).sendMessage(any(TextMessage.class));

        // 송신을 멈출 래치를 설치한 뒤 실제 브리지 연결 상태를 만든다.
        handler.handleMessage(browser, new TextMessage(CONNECT));
        connecting.complete(upstream);
        var sending = CompletableFuture.runAsync(() -> listener.get().onText(upstream, "synthetic", true));
        CompletableFuture<Void> closing = null;
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));

            // 실행 — 송신을 아직 풀지 않은 상태에서 종료가 반환해야 한다.
            closing = CompletableFuture.runAsync(() -> {
                if (shutdown) handler.destroy();
                else handler.afterConnectionClosed(browser, CloseStatus.NORMAL);
            });
            closing.get(2, TimeUnit.SECONDS);

            // 검증 — upstream abort 예약도 브라우저 송신 완료와 독립적이다.
            int expectedCode = shutdown ? CloseStatus.GOING_AWAY.getCode() : CloseStatus.NORMAL.getCode();
            verify(upstream).sendClose(expectedCode, "");
            assertFalse(sending.isDone());
            timers.getLast().run();
            verify(upstream).abort();
            assertFalse(open.get());
            if (shutdown) verify(scheduler).shutdown();
        } finally {
            // 검증 실패 시에도 막아 둔 송신을 풀고 테스트에서 만든 비동기 작업을 모두 회수한다.
            release.countDown();
            sending.get(3, TimeUnit.SECONDS);
            if (closing != null) closing.get(3, TimeUnit.SECONDS);
        }
    }

    // 실제 연결 생성 코드는 고정 대상과 허용 헤더, 협상한 프로토콜만 빌더에 전달해야 한다.
    @Test
    void production_connector_forwards_only_server_credential_origin_and_selected_protocol() throws Exception {
        // 준비
        handler.destroy();
        open.set(true);
        var target = mock(ChatGatewayTarget.class);
        var http = mock(HttpClient.class);
        var builder = mock(WebSocket.Builder.class);
        when(target.httpClient()).thenReturn(http);
        when(target.webSocketUri()).thenReturn(URI.create("wss://fixed.example.invalid/ws/chat"));
        when(http.newWebSocketBuilder()).thenReturn(builder);
        when(builder.connectTimeout(any(Duration.class))).thenReturn(builder);
        when(builder.header(anyString(), anyString())).thenReturn(builder);
        when(builder.subprotocols(anyString(), any(String[].class))).thenReturn(builder);
        when(builder.buildAsync(any(), any())).thenReturn(connecting);
        when(browser.getAcceptedProtocol()).thenReturn("v12.stomp");
        headers.setOrigin("https://frontend.example.invalid");
        headers.set("Host", "forged.example.invalid");
        headers.set("X-Forwarded-Host", "forged.example.invalid");

        // 상류 빌더와 브라우저 헤더를 준비한 뒤 테스트용 커넥터를 실제 구성으로 교체한다.
        handler = new ChatGatewayWebSocketHandler(properties, target, tokens, users);
        handler.afterConnectionEstablished(browser);

        // 실행
        handler.handleMessage(browser, new TextMessage(CONNECT));
        connecting.complete(upstream);

        // 검증 — 실제 네트워크/TLS 시험은 별도 interop이며 여기서는 builder 호출 경계만 검사한다.
        verify(builder).header(ChatGatewayWebSocketHandler.SERVICE_HEADER, "Bearer synthetic-service-token");
        verify(builder).header("Origin", "https://frontend.example.invalid");
        verify(builder, times(2)).header(anyString(), anyString());
        verify(builder).subprotocols("v12.stomp");
        verify(builder).buildAsync(eq(URI.create("wss://fixed.example.invalid/ws/chat")), any());
    }

    // 업그레이드 단계에서 서비스 자격 헤더와 지원하지 않는 프로토콜을 거부하고 정상 제안은 수용한다.
    @Test
    void handshake_rejects_forged_service_header_and_unsupported_protocol() {
        // 준비
        var interceptor = new ChatGatewayWebSocketConfiguration.IngressHandshake();
        var request = mock(ServerHttpRequest.class);
        var response = mock(ServerHttpResponse.class);
        when(request.getHeaders()).thenReturn(headers);
        headers.set(ChatGatewayWebSocketHandler.SERVICE_HEADER, "forged");

        // 실행 / 검증
        assertFalse(interceptor.beforeHandshake(request, response, handler, new HashMap<>()));
        verify(response).setStatusCode(HttpStatus.FORBIDDEN);

        // 두 번째 케이스에서 첫 번째 오류 조건을 제거해 프로토콜 거부를 독립적으로 검증한다.
        headers.remove(ChatGatewayWebSocketHandler.SERVICE_HEADER);
        headers.set("Sec-WebSocket-Protocol", "unsupported");
        assertFalse(interceptor.beforeHandshake(request, response, handler, new HashMap<>()));
        verify(response).setStatusCode(HttpStatus.BAD_REQUEST);

        // 지원 프로토콜로 바꿔 다른 오류가 없으면 업그레이드가 허용되는지 확인한다.
        headers.set("Sec-WebSocket-Protocol", "v12.stomp, v11.stomp");
        assertTrue(interceptor.beforeHandshake(request, response, handler, new HashMap<>()));
    }

    // 중복 Origin을 업그레이드 검사에서 막고, 핸들러도 브라우저의 내부 인증 헤더를 별도로 거부하는지 확인한다.
    @Test
    void duplicate_origin_is_rejected_and_forged_header_is_also_checked_after_upgrade() throws Exception {
        // 준비
        var request = mock(ServerHttpRequest.class);
        var response = mock(ServerHttpResponse.class);
        when(request.getHeaders()).thenReturn(headers);
        headers.add("Origin", "https://one.example.invalid");
        headers.add("Origin", "https://two.example.invalid");

        // 실행 / 검증
        assertFalse(new ChatGatewayWebSocketConfiguration.IngressHandshake()
                .beforeHandshake(request, response, handler, new HashMap<>()));

        // 업그레이드 검사와 별개로 연결 핸들러가 같은 인증 경계를 적용하는지 호출해 확인한다.
        headers.set(ChatGatewayWebSocketHandler.SERVICE_HEADER, "forged");
        handler.afterConnectionEstablished(browser);
        verify(browser).close(CloseStatus.POLICY_VIOLATION);
        verifyNoInteractions(users, tokens);
    }
}
