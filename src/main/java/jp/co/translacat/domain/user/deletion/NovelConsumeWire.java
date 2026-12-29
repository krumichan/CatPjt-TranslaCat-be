package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Clock;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;

/** Go 전용 루프백 TLS 수신계다. 계정 API·공개 Spring 라우트를 통해 확정 권한을 위임하지 않는다. */
final class NovelConsumeWire {
    private static final String PREFIX = "/internal/v2/novel/core/";
    private static final Base64.Encoder ENCODE = Base64.getUrlEncoder().withoutPadding();
    private final ObjectMapper json = new ObjectMapper();
    private final NovelCoreConsume coordinator;
    private final PublicKey tlsPeer;
    private final PublicKey dispatch;
    private final PrivateKey completion;
    private final Clock clock;

    /** 양쪽 TLS 인증과는 별도로 Go 요청 검증과 Core 응답 서명에 전용 권한을 받는다. */
    NovelConsumeWire(NovelCoreConsume coordinator, PublicKey tlsPeer, PublicKey dispatch, PrivateKey completion,
            Clock clock) {
        this.coordinator = Objects.requireNonNull(coordinator);
        this.tlsPeer = Objects.requireNonNull(tlsPeer);
        this.dispatch = Objects.requireNonNull(dispatch);
        this.completion = Objects.requireNonNull(completion);
        this.clock = Objects.requireNonNull(clock);
        if (tlsPeer.equals(dispatch)) {
            throw new IllegalArgumentException("Go TLS and dispatch require independent keys");
        }
    }

    /** 공개 앱과 다른 로컬 소켓을 연다. 호출자는 수명 주기와 전용 작업 큐를 관리한다. */
    HttpsServer listen(int port, SSLContext tls, Executor executor) throws IOException {
        return listen(port, tls, executor, null);
    }

    /** 원격 위임판이 명시된 경우에만 기존 소비 소켓에 role 0 승인 입구를 등록한다. */
    HttpsServer listen(int port, SSLContext tls, Executor executor, CoreCustodyApproval approval)
            throws IOException {
        var server = HttpsServer.create(new InetSocketAddress("127.0.0.1", port), 8);
        server.setHttpsConfigurator(new HttpsConfigurator(tls) {
            @Override
            public void configure(HttpsParameters target) {
                var parameters = tls.getDefaultSSLParameters();
                parameters.setNeedClientAuth(true);
                target.setSSLParameters(parameters);
            }
        });
        server.setExecutor(executor);
        for (String action : List.of("commit", "status")) {
            server.createContext(PREFIX + action, exchange -> handle(exchange, action));
        }
        if (approval != null) {
            server.createContext(CoreCustodyApproval.PATH, call -> handleApproval(call, approval));
        }
        server.start();
        return server;
    }

    // 별도 승인 응답은 같은 mTLS 역할과 고정 경로에서만 내보낸다. 완료 영수증을 만들지 않는다.
    private void handleApproval(HttpExchange exchange, CoreCustodyApproval approval) throws IOException {
        try (exchange) {
            byte[] signature = null;
            try {
                var peer = ((HttpsExchange) exchange).getSSLSession().getPeerCertificates()[0].getPublicKey();
                var headers = exchange.getRequestHeaders();
                var grants = headers.get(CoreCustodyApproval.GRANT_HEADER);
                if (tlsPeer.equals(peer) && "POST".equals(exchange.getRequestMethod())
                        && CoreCustodyApproval.PATH.equals(exchange.getRequestURI().toString())
                        && List.of("application/json").equals(headers.get("Content-Type"))
                        && (grants == null || grants.size() == 1)) {
                    var body = exchange.getRequestBody().readNBytes(CoreCustodyApproval.MAX_MESSAGE + 1);
                    signature = approval.authorize(body, grants == null ? null : grants.getFirst());
                }
            } catch (IOException | RuntimeException denied) {
                signature = null;
            }
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            if (signature == null) {
                exchange.sendResponseHeaders(503, -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, signature.length);
            exchange.getResponseBody().write(signature);
        }
    }

    // 정확한 주소와 인증 두 단계, 원래 요청의 정규 바이트를 대조한 뒤 확정 또는 조회를 분기한다.
    private void handle(HttpExchange exchange, String action) throws IOException {
        try (exchange) {
            Reply reply;
            try {
                var accepted = (HttpsExchange) exchange;
                var certs = accepted.getSSLSession().getPeerCertificates();
                if (!tlsPeer.equals(certs[0].getPublicKey()) || !"POST".equals(exchange.getRequestMethod())
                        || !(PREFIX + action).equals(exchange.getRequestURI().toString())
                        || !List.of("application/json").equals(exchange.getRequestHeaders().get("Content-Type"))) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                byte[] bytes = exchange.getRequestBody().readNBytes(2049);
                var signatures = exchange.getRequestHeaders().get("X-Novel-Dispatch");
                reply = signatures == null || signatures.size() != 1 ? null : call(action, bytes, signatures.getFirst());
            } catch (IOException | GeneralSecurityException | RuntimeException rejected) {
                reply = null;
            }
            if (reply == null) {
                exchange.sendResponseHeaders(503, -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Core-Completion", reply.signature());
            exchange.sendResponseHeaders(200, reply.body().length);
            exchange.getResponseBody().write(reply.body());
        }
    }

    // 새 요청 기한은 과거 영수증의 만료를 갱신하지 않으며, 이미 커밋된 경우에도 늦은 응답은 보류한다.
    private Reply call(String action, byte[] raw, String seal) throws IOException, GeneralSecurityException {
        if (raw.length == 0 || raw.length > 2048 || !seal.matches("[A-Za-z0-9_-]{86}")) {
            return null;
        }
        var claim = json.readValue(raw, Request.class);
        long now = clock.millis();
        if (claim == null || !Arrays.equals(raw, json.writeValueAsBytes(claim)) || !claim.valid(now)) {
            return null;
        }
        String request = DeletionTokens.hash(new String(raw, StandardCharsets.UTF_8));
        byte[] signature = Base64.getUrlDecoder().decode(seal);
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(dispatch);
        verifier.update(text("novel/core-dispatch/1/" + action + "/" + request));
        if (!ENCODE.encodeToString(signature).equals(seal) || !verifier.verify(signature)) {
            return null;
        }
        String receipt = "commit".equals(action) ? coordinator.commit(claim, clock.instant()) : coordinator.receipt(claim);
        if (!digest(receipt) || clock.millis() >= claim.until()) {
            return null;
        }
        byte[] body = json.writeValueAsBytes(new Completion(claim.intent(), claim.challenge(), "COMMITTED", receipt,
                claim.until()));
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(completion);
        signer.update(text("novel/core-completion/1/" + action + "/" + request + "/"
                + DeletionTokens.hash(new String(body, StandardCharsets.UTF_8))));
        return new Reply(body, ENCODE.encodeToString(signer.sign()));
    }

    private static byte[] text(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean digest(String value) {
        return value != null && value.matches("[0-9a-f]{64}") && !value.equals("0".repeat(64));
    }

    record Binding(String scope, String acceptance, long lease, long epoch, String request, String registry,
                   String manifest, String evidence) {
        /** 접수 때 고정한 원본 조건과 승인된 범위를 하나의 불변 소비 지문으로 묶는다. */
        String intent() {
            return DeletionTokens.hash("novel/consume/1/" + scope + "/" + acceptance + "/" + lease + "/" + epoch
                    + "/" + request + "/" + registry + "/" + manifest + "/" + evidence);
        }
    }

    @JsonPropertyOrder({"intent", "scope", "acceptance", "lease", "epoch", "request", "registry", "manifest",
            "evidence", "challenge", "until"})
    record Request(String intent, String scope, String acceptance, long lease, long epoch, String request,
                   String registry, String manifest, String evidence, String challenge, long until) {
        /** 상태 조회 challenge와 시각은 소비를 만들 때 받은 증거에 영향을 주지 않는다. */
        Binding binding() {
            return new Binding(scope, acceptance, lease, epoch, request, registry, manifest, evidence);
        }

        /** 정규 지문과 짧은 전송 유효기간을 확인한다. 실제 임대 마감은 commit에서 따로 적용한다. */
        boolean valid(long now) {
            return digest(intent) && digest(scope) && digest(acceptance) && digest(request) && digest(registry)
                    && digest(manifest) && digest(evidence) && digest(challenge) && lease > 0 && epoch > 0
                    && until > now && until - now <= 5000 && binding().intent().equals(intent);
        }
    }

    @JsonPropertyOrder({"intent", "challenge", "state", "receipt", "until"})
    private record Completion(String intent, String challenge, String state, String receipt, long until) {}
    private record Reply(byte[] body, String signature) {}
}
