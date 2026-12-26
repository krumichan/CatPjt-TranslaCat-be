package jp.co.translacat.domain.voice.websocket.service;

import jp.co.translacat.global.config.AiServiceConnection;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.voice.config.VoicePolicyProperties;
import jp.co.translacat.domain.voice.model.VoiceStreamContext;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.domain.voice.support.VoicePolicy;
import jp.co.translacat.global.exception.BusinessException;

import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

@Component
public class VoiceAiStreamClient {
    private final ObjectMapper objectMapper;
    private final VoicePolicyProperties policy;
    private final String aiServerUrl;
    private final String aiServerApiKey;
    private final HttpClient httpClient;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicLong circuitOpenUntil = new AtomicLong();

    // 음성 소켓은 실제 요청에서만 열고 분리된 연결의 주소와 키는 비워 둔다.
    @Autowired
    VoiceAiStreamClient(ObjectMapper objectMapper, VoicePolicyProperties policy, Environment environment) {
        this(objectMapper, policy, AiServiceConnection.shared(environment));
    }

    private VoiceAiStreamClient(ObjectMapper objectMapper, VoicePolicyProperties policy, AiServiceConnection connection) {
        this(objectMapper, policy, connection.url(), connection.key());
    }

    /** 지정한 음성 서비스의 접속 기한과 인증 정보를 보관한다. */
    public VoiceAiStreamClient(ObjectMapper objectMapper, VoicePolicyProperties policy,
            String aiServerUrl, String aiServerApiKey) {
        this.objectMapper = objectMapper;
        this.policy = policy;
        this.aiServerUrl = aiServerUrl;
        this.aiServerApiKey = aiServerApiKey;
        this.httpClient =
                HttpClient.newBuilder().connectTimeout(Duration.ofMillis(policy.getAiConnectTimeoutMs())).build();
    }

    /**
     * Voice AI 소켓을 인증해 열고 STREAM_OPEN을 전송한다. 회로가 열려 있거나 연결·전송이 실패하면 future를 실패로 끝낸다.
     * @param context 연결할 공개 세션과 채널 및 저장 정책
     * @param onText 조립된 AI 텍스트 이벤트를 처리할 콜백
     * @param onError 비동기 소켓 오류를 처리할 콜백
     * @param onClosed AI 소켓의 전송 계층 종료 콜백
     * @return 소켓을 열고 초기 메시지 전송까지 마친 연결. STREAM_READY 확인은 호출자가 처리한다.
     */
    public CompletableFuture<Connection> connect(
            VoiceStreamContext context, Consumer<String> onText, Consumer<Throwable> onError, Runnable onClosed) {
        if (aiServerUrl.isBlank() || aiServerApiKey.isBlank()) {
            return CompletableFuture.failedFuture(
                    new BusinessException("Voice AI disabled.", VoiceErrorCode.AI_CIRCUIT_OPEN));
        }
        if (System.currentTimeMillis() < circuitOpenUntil.get()) {
            return CompletableFuture.failedFuture(
                    new BusinessException("Voice AI circuit breaker is open.", VoiceErrorCode.AI_CIRCUIT_OPEN));
        }

        // 회로가 허용할 때만 인증 소켓을 연다. 소켓 생성 자체가 아니라 초기 전송까지 성공한 뒤 실패 횟수를 초기화한다.
        Listener listener = new Listener(onText, onError, onClosed);
        CompletableFuture<Connection> result =
                httpClient.newWebSocketBuilder()
                        .connectTimeout(Duration.ofMillis(policy.getAiConnectTimeoutMs()))
                        .header("X-API-KEY", aiServerApiKey)
                        .buildAsync(streamUri(), listener)
                        .thenCompose(socket -> {
                            Connection connection = new Connection(socket);
                            return connection.sendText(buildStreamOpen(context)).thenApply(ignored -> {
                                consecutiveFailures.set(0);
                                return connection;
                            });
                        });

        // 연결과 초기 전송을 포함한 전체 결과가 실패할 때 회로의 실패 횟수에 반영한다.
        result.whenComplete((ignored, error) -> {
            if (error != null) {
                registerFailure();
            }
        });

        return result;
    }

    // 현재 세션의 언어 상태와 PCM 형식, 저장 정책을 AI 시작 프레임으로 직렬화한다. 조립 오류는 스트림 시작 실패다.
    private String buildStreamOpen(VoiceStreamContext context) {
        try {
            JsonNode storedPolicy = objectMapper.readTree(context.policySnapshot());
            var root = objectMapper.createObjectNode();
            root.put("type", "STREAM_OPEN");
            root.put("requestId", UUID.randomUUID().toString());
            root.put("sessionId", context.sessionId());
            root.put("channel", context.channel().name());
            root.put("mode", context.mode().name());
            root.put("processingMode", storedPolicy.path("processingMode").asText("LIVE"));
            root.put("sourceLanguageMode", context.sourceLanguageMode().name());

            // 재연결에 넘기는 수동·최근 확정 언어는 실제 값과 null을 구분해 전송한다.
            if (context.manualSourceLanguage() == null) {
                root.putNull("manualSourceLanguage");
            } else {
                root.put("manualSourceLanguage", context.manualSourceLanguage());
            }

            if (context.lastLockedLanguage() == null) {
                root.putNull("lastLockedLanguage");
            } else {
                root.put("lastLockedLanguage", context.lastLockedLanguage());
            }
            root.put("targetLanguage", context.targetLanguage());
            if (!context.meetingLanguages().isEmpty()) {
                root.set("meetingLanguages", objectMapper.valueToTree(context.meetingLanguages()));
            }

            // 세션 상태를 채운 뒤 현재 스트림 PCM 규격과 프레임 길이를 별도로 넣는다.
            var audio = root.putObject("audioFormat");
            audio.put("encoding", "PCM_S16LE");
            audio.put("sampleRate", VoicePolicy.PCM_S16LE_SAMPLE_RATE);
            audio.put("channels", VoicePolicy.PCM_S16LE_CHANNELS);
            audio.put("frameDurationMs", policy.getFrameDurationMs());

            // 최초 생성 정책을 우선해 세션 내 규칙이 바뀌지 않게 한다. 이전 버전에 없는 필드만 현재 기본값으로 보완한다.
            var aiPolicy = root.putObject("policy");
            aiPolicy.put("endpointingSilenceMs",
                    storedPolicy.path("endpointingSilenceMs").asInt(policy.getEndpointingSilenceMs()));
            aiPolicy.put("minUtteranceDurationMs",
                    storedPolicy.path("minUtteranceDurationMs").asInt(policy.getMinUtteranceDurationMs()));
            aiPolicy.put("maxUtteranceDurationMs",
                    storedPolicy.path("maxUtteranceDurationMs").asInt(policy.getMaxUtteranceDurationMs()));
            aiPolicy.put("languageLockConfidence",
                    storedPolicy.path("languageLockConfidence").asDouble(policy.getLanguageLockConfidence()));
            aiPolicy.put("languageSwitchConfidence",
                    storedPolicy.path("languageSwitchConfidence").asDouble(policy.getLanguageSwitchConfidence()));
            aiPolicy.put("languageSwitchConsecutiveCount",
                    storedPolicy.path("languageSwitchConsecutiveCount")
                            .asInt(policy.getLanguageSwitchConsecutiveCount()));

            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            throw new BusinessException("Failed to create AI Voice STREAM_OPEN.", VoiceErrorCode.AI_STREAM_OPEN_FAILED);
        }
    }

    // 구성된 AI 서버 주소의 HTTP 계열 스킴을 WebSocket으로 바꾸고 내부 스트림 경로를 붙인다.
    private URI streamUri() {
        String base = aiServerUrl.endsWith("/") ? aiServerUrl.substring(0, aiServerUrl.length() - 1) : aiServerUrl;

        if (base.startsWith("https://")) {
            base = "wss://" + base.substring("https://".length());
        } else if (base.startsWith("http://")) {
            base = "ws://" + base.substring("http://".length());
        }

        return URI.create(base + "/internal/v1/voice/streams");
    }

    // 연속 실패가 임곗값에 도달하면 다음 연결을 보류할 시각을 기록하고 집계를 초기화한다.
    private void registerFailure() {
        if (consecutiveFailures.incrementAndGet() < policy.getAiCircuitFailureThreshold()) {
            return;
        }

        // 임곗값을 넘은 경우에만 다음 연결 시도에서 읽을 새 회로 종료 시각을 게시한다.
        circuitOpenUntil.set(System.currentTimeMillis() + policy.getAiCircuitOpenSeconds() * 1000L);
        consecutiveFailures.set(0);
    }

    public static final class Connection {
        private final WebSocket socket;
        private CompletableFuture<Void> sendTail = CompletableFuture.completedFuture(null);

        private Connection(WebSocket socket) {
            this.socket = socket;
        }

        public CompletableFuture<Void> sendBinary(byte[] bytes) {
            return enqueue(() -> socket.sendBinary(ByteBuffer.wrap(bytes), true).thenApply(ignored -> null));
        }

        public CompletableFuture<Void> sendText(String text) {
            return enqueue(() -> socket.sendText(text, true).thenApply(ignored -> null));
        }

        public void abort() {
            socket.abort();
        }

        // 같은 소켓의 음성·제어 송신을 등록 순서대로 연결한다. 호출자는 자기 송신 실패를 받지만 이전 실패가 다음 송신을 생략시키지 않는다.
        private synchronized CompletableFuture<Void> enqueue(Supplier<CompletableFuture<Void>> sender) {
            CompletableFuture<Void> next =
                    sendTail.handle((ignored, error) -> null).thenCompose(ignored -> sender.get());
            sendTail = next;
            return next;
        }
    }

    private static final class Listener implements WebSocket.Listener {
        private final Consumer<String> onText;
        private final Consumer<Throwable> onError;
        private final Runnable onClosed;
        private final StringBuilder textBuffer = new StringBuilder();

        private Listener(Consumer<String> onText, Consumer<Throwable> onError, Runnable onClosed) {
            this.onText = onText;
            this.onError = onError;
            this.onClosed = onClosed;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        // AI가 나누어 보낸 텍스트를 합치고 마지막 조각을 받은 때만 전체 이벤트를 전달한다.
        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            synchronized (textBuffer) {
                textBuffer.append(data);
                if (last) {
                    String message = textBuffer.toString();
                    textBuffer.setLength(0);
                    onText.accept(message);
                }
            }

            // 현재 조각을 안전하게 저장하거나 콜백으로 전달한 뒤 다음 수신을 요청한다.
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            onClosed.run();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            onError.accept(error);
        }
    }
}
