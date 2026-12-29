package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 동일 Core 임대의 증명만 전용 mTLS 역할에서 가져온다. 독립 승인이나 업무 효과를 생성하지 않는다. */
final class CoreHistoryTransport implements LiveRosterChannel.Transport {
    private static final Duration CONNECT = Duration.ofMillis(1500);
    private static final String API = "/internal/v2/novel/core/";
    private final ObjectMapper json = new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final NovelSettlement settlement;
    private final URI origin;
    private final String policy;
    private final PublicKey admissionAuthority;
    private final HttpClient http;
    private final Clock clock;

    /** Wake와 같은 전용 클라이언트 TLS 및 별도 승인 공개키를 고정한다. */
    CoreHistoryTransport(JdbcTemplate jdbc, NovelSettlement settlement, int port, SSLContext tls, String policy,
            PublicKey admissionAuthority, Clock clock) {
        if (port < 1024 || port > 65535 || !digest(policy)) {
            throw new IllegalArgumentException("NOVEL_HISTORY_TRANSPORT_SETTINGS");
        }
        this.jdbc = jdbc;
        this.settlement = settlement;
        this.policy = policy;
        this.admissionAuthority = java.util.Objects.requireNonNull(admissionAuthority);
        this.clock = clock;
        origin = URI.create("https://127.0.0.1:" + port);
        http = HttpClient.newBuilder().sslContext(tls).connectTimeout(CONNECT)
                .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** 계정과 무관한 준비만 확인하며 소비나 상태 변경 요청을 보내지 않는다. */
    @Override
    public boolean readyForAdmission() {
        try {
            var request = new AdmissionRequest(NovelSettlement.nonce(), clock.millis() + 2400);
            var reply = request("admission", request, request.until());
            if (reply.statusCode() != 200 || !jsonResponse(reply)) {
                return false;
            }
            var receipt = decode(reply.body(), AdmissionReply.class, 2048);
            long now = clock.millis();
            if (!policy.equals(receipt.policy()) || !request.challenge().equals(receipt.challenge())
                    || receipt.until() != request.until() || now >= receipt.until()
                    || receipt.approvedUntil() <= now || receipt.approvedUntil() - now > 30_000) {
                return false;
            }
            return validApproval(receipt);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception unavailable) {
            return false;
        }
    }

    /** 현재 원장에 해당하는 두 정규 명령을 제출하고 같은 임대의 서명 응답만 검증기에 전달한다. */
    @Override
    public LiveRosterChannel.Round current(NovelSettlement.Claim claim, String scope) throws Exception {
        String registry = registry(claim);
        if (!digest(registry) || !settlement.rangeScope(claim).equals(scope)) {
            return null;
        }
        var freeze = settlement.signedRange("freeze", scope, claim);
        var confirm = settlement.signedRange("confirm", scope, claim);
        long stop = Math.min(claim.deadline(), clock.millis() + 12_000);

        // 202는 현재 명령의 접수 대기다. 그 밖의 실패, 임대 만료, 출처 변경을 자동 복구하지 않는다.
        while (clock.millis() < stop) {
            long until = Math.min(stop, clock.millis() + 2400);
            var call = new FramesRequest(registry, freeze.body(), freeze.signature(), confirm.body(),
                    confirm.signature(), NovelSettlement.nonce(), until);
            var response = request("frames", call, until);
            if (response.statusCode() == 202 && response.body().length == 0) {
                Thread.sleep(Math.max(1, Math.min(170, stop - clock.millis())));
                continue;
            }
            if (response.statusCode() != 200 || !jsonResponse(response)) {
                return null;
            }
            var receipt = decode(response.body(), FramesReply.class, 16_384);
            if (!policy.equals(receipt.policy()) || !call.challenge().equals(receipt.challenge())
                    || receipt.until() != until || clock.millis() >= until
                    || !DeletionTokens.hash(freeze.body()).equals(receipt.freeze().Request())
                    || !DeletionTokens.hash(confirm.body()).equals(receipt.confirm().Request())
                    || !registry.equals(registry(claim))) {
                return null;
            }
            return new LiveRosterChannel.Round(receipt.freeze().toPhase(), receipt.confirm().toPhase());
        }
        return null;
    }

    // 이미 공통 조정기가 발급한 임대만 읽는다. 다른 계정 DB, 자료 범위, 사용자 요청권을 조회하지 않는다.
    private String registry(NovelSettlement.Claim claim) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            return null;
        }
        var rows = jdbc.queryForList("""
                select o.finalization_plan_digest from account_deletion_operation o
                join account_deletion_step s on s.operation_id=o.operation_id and s.step='CORE_FINALIZE'
                join `user` u on u.id=o.user_id and u.account_state='DELETION_PENDING'
                where o.operation_id=? and o.user_id=? and o.status='PENDING' and o.finalization_version=2
                    and o.novel_acceptance=? and o.novel_nonce=? and o.novel_lease=?
                    and s.status='RUNNING' and s.lease_id=? and s.next_attempt_at>UTC_TIMESTAMP(6)
                """, String.class, claim.operation(), claim.actor(), claim.acceptance(), claim.challenge(),
                claim.lease(), claim.token());
        return rows.size() == 1 ? rows.getFirst() : null;
    }

    // Core 승인과 증거 수신에 사용한 키 대신 현재 독립 승인자의 무패딩 Ed25519 증거만 받는다.
    private boolean validApproval(AdmissionReply reply) throws Exception {
        if (reply.proof() == null || !reply.proof().matches("[A-Za-z0-9_-]{86}")) {
            return false;
        }
        byte[] signature = Base64.getUrlDecoder().decode(reply.proof());
        if (!Base64.getUrlEncoder().withoutPadding().encodeToString(signature).equals(reply.proof())) {
            return false;
        }
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(admissionAuthority);
        verifier.update(("novel/core-admission/1/" + policy + "/" + reply.approvedUntil())
                .getBytes(StandardCharsets.UTF_8));
        return verifier.verify(signature);
    }

    private HttpResponse<byte[]> request(String endpoint, Object payload, long until) throws Exception {
        long time = until - clock.millis();
        if (time <= 0) {
            throw new IOException("Novel history deadline");
        }
        var call = HttpRequest.newBuilder(origin.resolve(API + endpoint)).timeout(Duration.ofMillis(time))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload))).build();
        var pending = http.sendAsync(call, ignored -> new AccountDeletionRemoteClients.BoundedBody());
        try {
            return pending.get(time, TimeUnit.MILLISECONDS);
        } finally {
            pending.cancel(true);
        }
    }

    private boolean jsonResponse(HttpResponse<?> response) {
        return response.headers().allValues("Content-Type").equals(java.util.List.of("application/json"))
                && response.headers().allValues("Content-Encoding").isEmpty();
    }

    private <T> T decode(byte[] bytes, Class<T> target, int max) throws IOException {
        if (bytes.length == 0 || bytes.length > max) {
            throw new IOException("Novel history response size");
        }
        T value = json.readValue(bytes, target);
        if (value == null || !Arrays.equals(bytes, json.writeValueAsBytes(value))) {
            throw new IOException("Novel history response encoding");
        }
        return value;
    }

    private static boolean digest(String value) {
        return value != null && value.matches("[a-f0-9]{64}") && !value.equals("0".repeat(64));
    }

    @JsonPropertyOrder({"challenge", "until"})
    record AdmissionRequest(String challenge, long until) {}

    @JsonPropertyOrder({"policy", "challenge", "until", "approvedUntil", "proof"})
    record AdmissionReply(String policy, String challenge, long until, long approvedUntil, String proof) {}

    @JsonPropertyOrder({"registry", "freeze", "freezeSignature", "confirm", "confirmSignature", "challenge", "until"})
    record FramesRequest(String registry, String freeze, String freezeSignature, String confirm, String confirmSignature,
                         String challenge, long until) {}

    @JsonPropertyOrder({"policy", "challenge", "until", "freeze", "confirm"})
    record FramesReply(String policy, String challenge, long until, Phase freeze, Phase confirm) {}

    @JsonPropertyOrder({"Go", "Legacy", "Object", "Spool"})
    record Seals(String Go, String Legacy, String Object, String Spool) {}

    @JsonPropertyOrder({"Scope", "Request", "Root", "Plan", "Chain", "Kind", "Completion", "Go", "Legacy", "Joint",
            "Epoch", "Until", "Seals"})
    record Phase(String Scope, String Request, String Root, String Plan, String Chain, String Kind,
                 String Completion, long Go, long Legacy, long Joint, long Epoch, long Until, Seals Seals) {
        LiveRosterChannel.Phase toPhase() {
            return new LiveRosterChannel.Phase(Scope, Request, Root, Plan, Chain, Kind, Completion, Go, Legacy,
                    Joint, Epoch, Until, Map.of("Go", Seals.Go(), "Legacy", Seals.Legacy(),
                        "Object", Seals.Object(), "Spool", Seals.Spool()));
        }
    }
}
