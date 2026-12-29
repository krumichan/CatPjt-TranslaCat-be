package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 내부 서명 접수와 Go OV2 완료 응답 및 별도 소유자들의 같은 원장 증명을 확인한다. */
@Component
@ConditionalOnProperty(name = "novel.settlement.enabled", havingValue = "true")
final class NovelSettlement {
    static final List<String> STEPS = List.of("SRC:NOVEL", "NOVEL_REMOTE", "NOVEL_JOINT");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final URI go;
    private final URI owner;
    private final String bearer;
    private final String namespace;
    private final byte[] correlation;
    private final PrivateKey core;
    private final List<PublicKey> keys;
    private final String fingerprint;

    enum Mode { EXISTING, HOLD, JOINT }
    record Claim(long actor, String operation, String acceptance, long lease, String token,
                 String challenge, long deadline) {}
    record Proof(Claim claim, long until, String digest, String manifest) {}
    record Frozen(String action, String scope, Claim claim) {}
    record Receipt(String action, String scope, String challenge, String acceptance, long lease, long epoch,
                   String chain, long until, String versions, String evidence, long records, long witnesses,
                   long positions, long objects, long spool, boolean exclusive, boolean drained,
                   boolean legacyComplete, boolean uncertain) {}

    // 활성 설치에서만 필요한 키를 열고 내장 정리기가 없는 전용 모드를 확인한다.
    @Autowired
    NovelSettlement(NovelGatewayProperties gateway, @Value("${novel.gateway.legacy-cleanup-enabled:true}") boolean legacy,
                    @Value("${novel.settlement.owner}") URI owner, @Value("${novel.settlement.directory}") Path dir)
            throws Exception {
        this(gateway.deletionOrigin(), gateway.getAccountDeletionToken(), owner, Files.readString(dir.resolve("namespace")).strip(),
                HEX.parseHex(Files.readString(dir.resolve("correlation")).strip()),
                KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(dir.resolve("core.pk8")))),
                List.of(publicKey(dir, "go"), publicKey(dir, "legacy"), publicKey(dir, "object"), publicKey(dir, "spool")));
        check(!legacy && gateway.isNativeEnabled() && dir.isAbsolute() && "https".equals(owner.getScheme())
                && owner.getHost() != null && owner.getRawUserInfo() == null && owner.getQuery() == null
                && owner.getFragment() == null && owner.getPath().matches("/?"));
    }

    // 테스트는 격리된 루프백과 일회용 키를 직접 주입한다.
    NovelSettlement(URI go, String bearer, URI owner, String namespace, byte[] correlation,
                    PrivateKey core, List<PublicKey> keys) throws Exception {
        check(go != null && owner != null && bearer != null && digest(namespace)
                && correlation.length == 32 && !MessageDigest.isEqual(correlation, new byte[32])
                && keys.size() == 4 && Set.copyOf(keys).size() == 4);
        this.go = go;
        this.bearer = bearer;
        this.owner = owner;
        this.namespace = namespace;
        this.correlation = correlation.clone();
        this.core = core;
        this.keys = List.copyOf(keys);
        var challenge = utf("novel/core/pin/v1/" + namespace);
        var pin = sign(challenge);
        for (var key : keys) check(!verified(key, challenge, pin));
        fingerprint = hash(json.writeValueAsBytes(List.of(go.toString(), owner.toString(), namespace,
                pin, tag(1, "00000000-0000-0000-0000-000000000000"),
                keys.stream().map(k -> URL.encodeToString(k.getEncoded())).toList())));
    }

    // 설정 전환이나 키 혼용 시 기존 접수에 새 권한을 부여하지 않는다.
    String authority() {
        return fingerprint;
    }

    // 각 임대의 고유 challenge와 최초 접수에만 사용한다.
    static String nonce() {
        byte[] data = new byte[32];
        RANDOM.nextBytes(data);
        return HEX.formatHex(data);
    }

    // 구 17표 소유자는 서명된 접수만 받는다. Core 계정 행이나 원본 경로를 조회할 필요가 없다.
    Proof inspect(Claim c) {
        try {
            check(c.actor > 0 && UUID.fromString(c.operation).toString().equals(c.operation)
                    && c.lease > 0 && digest(c.challenge) && digest(c.acceptance));
            String scope = tag(c.actor, c.operation);
            receipt("freeze", scope, c);

            // OV2의 원래 PUT으로 진행한다. 202 및 응답 유실은 임대를 만료시킨 뒤 같은 접수로 재확인한다.
            var url = go.resolve("/internal/v1/novel/account-deletions/" + c.actor + "/" + c.operation);
            var response = request(HttpRequest.newBuilder(url).header("Authorization", "Bearer " + bearer)
                    .header("X-Novel-Challenge", c.challenge).PUT(HttpRequest.BodyPublishers.noBody()));
            var body = json.readTree(response.body());
            check(body.isObject() && body.size() == 2 && c.operation.equals(body.path("operationId").textValue())
                    && "COMPLETED".equals(body.path("state").textValue()));

            // 별도 원본·스풀·구 소유자 서명과 Go가 보낸 7필드의 바이트까지 같아야 한다.
            var r = receipt("confirm", scope, c);
            check(r.epoch > 0 && digest(r.chain) && digest(r.versions) && digest(r.evidence)
                    && r.records == 1 && r.witnesses >= 4 && r.positions > 0 && r.objects == r.positions
                    && r.spool == r.positions && r.drained && r.exclusive && r.legacyComplete && !r.uncertain);
            var expected = List.of(scope, c.challenge, c.acceptance, c.lease, r.epoch, r.chain, r.until);
            String prefix = URL.encodeToString(json.writeValueAsBytes(expected)) + ".";
            var proofs = response.headers().allValues("X-Novel-Settlement");
            check(proofs.size() == 1 && proofs.getFirst().startsWith(prefix));
            byte[] signed = json.writeValueAsBytes(List.of("novel/wav/1/completed", expected));
            check(verified(keys.getFirst(), signed, proofs.getFirst().substring(prefix.length())));
            String manifest = hash(json.writeValueAsBytes(List.of(scope, c.acceptance, r.epoch, r.chain,
                    r.versions, r.positions)));
            return new Proof(c, r.until, hash(json.writeValueAsBytes(List.of(r, proofs.getFirst()))), manifest);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception unavailable) {
            // 비밀·영수증·원문은 로그나 실패 응답으로 전달하지 않는다.
        }
        return null;
    }

    // HTTP 본문은 확인 전까지 신뢰하지 않는다. freeze는 구 담당, confirm은 세 독립 담당이 서명한다.
    private Receipt receipt(String action, String scope, Claim claim) throws Exception {
        var command = json.writeValueAsBytes(new Frozen(action, scope, claim));
        var response = request(HttpRequest.newBuilder(owner.resolve("/internal/v1/novel/frozen-receipt"))
                .header("Content-Type", "application/json")
                .header("X-Core-Freeze", sign(utf("novel/freeze/1/" + hash(command))))
                .POST(HttpRequest.BodyPublishers.ofByteArray(command)));
        var bound = utf("novel/receipt/1/" + hash(command) + "/" + hash(response.body()));
        var roles = List.of("Legacy", "Object", "Spool");
        for (int i = 0; i < ("freeze".equals(action) ? 1 : 3); i++) {
            var values = response.headers().allValues("X-" + roles.get(i) + "-Proof");
            check(values.size() == 1 && verified(keys.get(i + 1), bound, values.getFirst()));
        }
        var r = json.readValue(response.body(), Receipt.class);
        long now = System.currentTimeMillis();
        check(MessageDigest.isEqual(response.body(), json.writeValueAsBytes(r)) && action.equals(r.action)
                && scope.equals(r.scope) && claim.challenge.equals(r.challenge) && claim.acceptance.equals(r.acceptance)
                && r.lease == claim.lease && r.until > now && r.until <= Math.min(now + 30000, claim.deadline)
                && !r.uncertain);
        return r;
    }

    // 기존 Core 응답 크기 제한과 호출 기한을 지킨다.
    private HttpResponse<byte[]> request(HttpRequest.Builder request) throws Exception {
        var task = client.sendAsync(request.timeout(Duration.ofSeconds(15)).build(),
                ignored -> new AccountDeletionRemoteClients.BoundedBody());
        try {
            var response = task.get(15, TimeUnit.SECONDS);
            check(response.statusCode() == 200);
            return response;
        } finally {
            if (!task.isDone()) task.cancel(true);
        }
    }

    /** 별도 range 검증기가 기존 승인 권한으로 만든 같은 요청 범위를 사용한다. */
    String rangeScope(Claim claim) {
        try {
            return tag(claim.actor(), claim.operation());
        } catch (Exception unavailable) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    /** 등록된 임대 명령만 기존 Core 동결 용도로 서명한다. 자격이나 개인키를 반환하지 않는다. */
    SignedRange signedRange(String action, String scope, Claim claim) throws Exception {
        check(("freeze".equals(action) || "confirm".equals(action)) && scope.equals(rangeScope(claim)));
        byte[] body = json.writeValueAsBytes(new Frozen(action, scope, claim));
        return new SignedRange(new String(body, java.nio.charset.StandardCharsets.UTF_8),
                sign(utf("novel/freeze/1/" + hash(body))));
    }

    /** 현재 원장을 통과한 OV2 역할 0의 고정 용도와 두 원문 지문만 서명한다. */
    byte[] signCustodyReply(byte[] command, byte[] approval) throws Exception {
        check(command.length == 32 && approval.length == 32);
        return Base64.getUrlDecoder().decode(sign(json.writeValueAsBytes(List.of(
                "novel/wav/1/reply", 0, custodyDigest(command), custodyDigest(approval)))));
    }

    // Go의 [32]byte JSON 배열은 Base64가 아닌 부호 없는 정수 배열이다.
    private static List<Integer> custodyDigest(byte[] bytes) {
        return java.util.stream.IntStream.range(0, bytes.length)
                .map(index -> Byte.toUnsignedInt(bytes[index])).boxed().toList();
    }

    record SignedRange(String body, String signature) {}

    /** 소유자 서명은 기존 설정의 고정 네 권한을 사용한다. 원격 응답에서 신뢰 키를 받지 않는다. */
    java.util.Map<ScopedNovelEvidence.Owner, PublicKey> rangeAuthorities() {
        return java.util.Map.of(ScopedNovelEvidence.Owner.GO, keys.get(0), ScopedNovelEvidence.Owner.LEGACY, keys.get(1),
                ScopedNovelEvidence.Owner.OBJECT, keys.get(2), ScopedNovelEvidence.Owner.SPOOL, keys.get(3));
    }

    /** 승인 공개키가 Core 요청이나 다른 범위 역할과 같은 경우 결합을 거부한다. */
    boolean separateAdmissionAuthority(PublicKey candidate) throws Exception {
        byte[] check = utf("novel/core-admission/key-separation/1");
        return !keys.contains(candidate) && !verified(candidate, check, sign(check));
    }

    // OV2의 고정 배열 표현만 사용한다.
    private String tag(long actor, String operation) throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(correlation, "HmacSHA256"));
        return HEX.formatHex(mac.doFinal(json.writeValueAsBytes(
                List.of("novel/wav/1", namespace, List.of("scope", actor, operation)))));
    }

    // 각 검증 역할의 공개키는 별도 고정 파일로 읽는다.
    private static PublicKey publicKey(Path dir, String name) throws Exception {
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Files.readAllBytes(dir.resolve(name + ".der"))));
    }

    // Core 서명은 동결 요청 도메인과 구성 지문에 한정한다.
    private String sign(byte[] data) throws Exception {
        var signature = Signature.getInstance("Ed25519");
        signature.initSign(core);
        signature.update(data);
        return URL.encodeToString(signature.sign());
    }

    // 서명 인코딩의 중복 표현도 거부한다.
    private static boolean verified(PublicKey key, byte[] data, String encoded) throws Exception {
        var bytes = Base64.getUrlDecoder().decode(encoded);
        if (bytes.length != 64 || !URL.encodeToString(bytes).equals(encoded)) return false;
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(data);
        return verifier.verify(bytes);
    }

    private static byte[] utf(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    // 원문 대신 동일성을 확인할 지문만 저장한다.
    private static String hash(byte[] data) throws Exception {
        return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static boolean digest(String value) {
        return value != null && value.matches("[0-9a-f]{64}") && !value.equals("0".repeat(64));
    }

    private static void check(boolean accepted) {
        if (!accepted) throw AccountDeletionRemoteClients.unavailable();
    }
}
