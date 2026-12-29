package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 각 소유자가 서명한 range/2 동결·종결과 Go의 별도 완료 도메인을 검증한다. */
final class NovelRangeProofVerifier {
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private final ObjectMapper json = new ObjectMapper();
    private final Map<ScopedNovelEvidence.Owner, PublicKey> owners;
    private final PublicKey goCompletion;
    private final Clock clock;

    /** SHA와 Ed25519는 고정 프로토콜의 표현 및 검증을 위해 제공된 공개키만 사용한다. */
    NovelRangeProofVerifier(Map<ScopedNovelEvidence.Owner, PublicKey> owners, PublicKey goCompletion, Clock clock) {
        if (!owners.keySet().equals(java.util.Set.of(ScopedNovelEvidence.Owner.values()))
                || owners.values().stream().anyMatch(java.util.Objects::isNull)
                || new HashSet<>(owners.values()).size() != owners.size() || goCompletion == null) {
            throw new IllegalArgumentException("Missing or reused novel range authority");
        }
        this.owners = Map.copyOf(owners);
        this.goCompletion = goCompletion;
        this.clock = clock;
    }

    /** 현재 요청 바이트와 네 범위 서명, 별도 Go 완료 헤더가 맞을 때만 검증된 결과를 반환한다. */
    ScopedNovelEvidence.Result verify(NovelSettlement.Claim claim, String scope, List<Receipt> freeze,
            List<Receipt> confirm, String goHeader) {
        try {
            if (!digest(scope) || claim == null || freeze == null || confirm == null || goHeader == null) {
                return null;
            }
            var before = verifyPhase(claim, scope, "freeze", freeze);
            var after = verifyPhase(claim, scope, "confirm", confirm);
            if (before == null || after == null || !before.range().samePlan(after.range())
                    || !verifyGo(claim, scope, after.range(), goHeader)) {
                return null;
            }
            Range plan = after.range();
            String manifest = DeletionTokens.hash(plan.root() + "/" + plan.plan());
            // 최종 권한만 전달한다. 동결 증거는 같은 원본·계획·역할을 검증할 때만 사용한다.
            var proofs = after.byOwner().values().stream().map(receipt -> new ScopedNovelEvidence.Verified(
                    receipt.owner(), claim, manifest, conclusion(receipt.verdict()),
                    Instant.ofEpochMilli(plan.until()), DeletionTokens.hash(receipt.signature()))).toList();
            return new ScopedNovelEvidence.Result(
                    new ScopedNovelEvidence.Plan(claim, plan.kind(), manifest, plan.go(), plan.legacy(), plan.joint()),
                    proofs, json.readTree(DECODER.decode(goHeader.split("\\.", -1)[0])).get(4).longValue());
        } catch (java.io.IOException | GeneralSecurityException | IllegalArgumentException invalid) {
            return null;
        }
    }

    // 각 역할의 메시지가 정확히 동일한 현재 freeze 또는 confirm 요청에 귀속되는지 확인한다.
    private Phase verifyPhase(NovelSettlement.Claim claim, String scope, String action, List<Receipt> receipts)
            throws java.io.IOException, GeneralSecurityException {
        String requestHash = DeletionTokens.hash(json.writeValueAsString(new NovelSettlement.Frozen(action, scope,
                claim)));
        var observed = new EnumMap<ScopedNovelEvidence.Owner, Receipt>(ScopedNovelEvidence.Owner.class);
        Range common = null;
        for (var receipt : receipts) {
            if (receipt == null || receipt.owner() == null || receipt.range() == null
                    || !action.equals(receipt.action()) || !requestHash.equals(receipt.requestHash())
                    || !receipt.range().valid(clock.instant(), claim.deadline())
                    || receipt.verdict() != expected(receipt.owner(), receipt.range(), action)
                    || common != null && !common.equals(receipt.range())
                    || observed.containsKey(receipt.owner())
                    || !verifySignature(owners.get(receipt.owner()), receipt.message(), receipt.signature())) {
                return null;
            }
            observed.put(receipt.owner(), receipt);
            common = receipt.range();
        }
        return observed.keySet().equals(owners.keySet()) ? new Phase(common, observed) : null;
    }

    // OV2 완료는 range 서명과 용도가 다르다. 같은 현재 Go 접수의 정규 7필드만 허용한다.
    private boolean verifyGo(NovelSettlement.Claim claim, String scope, Range range, String header)
            throws java.io.IOException, GeneralSecurityException {
        if (header.length() > 2048) {
            return false;
        }
        String[] parts = header.split("\\.", -1);
        if (parts.length != 2) {
            return false;
        }
        byte[] payload = DECODER.decode(parts[0]);
        var values = json.readTree(payload);
        if (values == null || !values.isArray() || values.size() != 7
                || !values.get(4).isIntegralNumber() || !values.get(4).canConvertToLong()
                || values.get(4).longValue() <= 0) {
            return false;
        }
        var expected = List.of(scope, claim.challenge(), claim.acceptance(), claim.lease(),
                values.get(4).longValue(), range.chain(), range.until());
        if (!ENCODER.encodeToString(json.writeValueAsBytes(expected)).equals(parts[0])) {
            return false;
        }
        String message = json.writeValueAsString(List.of("novel/wav/1/completed", expected));
        return verifySignature(goCompletion, message, parts[1]);
    }

    // 인증된 빈 범위에는 작업을 가정하지 않는다. 물리 소유자는 두 원본의 합집합을 책임진다.
    private static Verdict expected(ScopedNovelEvidence.Owner owner, Range range, String action) {
        boolean work = switch (owner) {
            case LEGACY -> range.legacy() > 0;
            case GO -> range.go() > 0;
            case OBJECT, SPOOL -> range.go() > 0 || range.legacy() > 0;
        };
        return !work ? Verdict.VERIFIED_EMPTY : "freeze".equals(action) ? Verdict.FROZEN : Verdict.SETTLED;
    }

    // verifyPhase가 이미 확인한 confirm의 두 종료 상태만 내부 증명 형태로 바꾼다.
    private static ScopedNovelEvidence.Conclusion conclusion(Verdict verdict) {
        return verdict == Verdict.VERIFIED_EMPTY ? ScopedNovelEvidence.Conclusion.VERIFIED_EMPTY
                : ScopedNovelEvidence.Conclusion.COMPLETED;
    }

    // 표준 Ed25519와 단일 Base64url 표현을 사용한다.
    private static boolean verifySignature(PublicKey key, String message, String encoded)
            throws GeneralSecurityException {
        if (encoded == null || encoded.length() != 86) {
            return false;
        }
        byte[] signature = DECODER.decode(encoded);
        if (signature.length != 64 || !ENCODER.encodeToString(signature).equals(encoded)) {
            return false;
        }
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(message.getBytes(StandardCharsets.UTF_8));
        return verifier.verify(signature);
    }

    private static boolean digest(String input) {
        return input != null && input.matches("[0-9a-f]{64}") && !input.equals("0".repeat(64));
    }

    enum Verdict { VERIFIED_EMPTY, FROZEN, SETTLED }

    record Range(String root, String plan, String chain, ScopedNovelEvidence.Scope kind,
                 long go, long legacy, long joint, long until) {
        // 양쪽 범위·교집합이 자료의 실제 구분과 맞고 기한이 짧게 유효해야 한다.
        boolean valid(Instant now, long leaseDeadline) {
            return digest(root) && digest(plan) && digest(chain) && kind != null
                    && kind != ScopedNovelEvidence.Scope.UNKNOWN && kind == ScopedNovelEvidence.classify(go, legacy, joint)
                    && until > now.toEpochMilli() && until <= Math.min(leaseDeadline, now.plusSeconds(30).toEpochMilli());
        }

        // 체인은 처리 중에 전진할 수 있지만 루트·계획과 독립 범위는 동일해야 한다.
        boolean samePlan(Range other) {
            return root.equals(other.root) && plan.equals(other.plan) && kind == other.kind
                    && go == other.go && legacy == other.legacy && joint == other.joint;
        }
    }

    record Receipt(ScopedNovelEvidence.Owner owner, String action, String requestHash, Range range,
                   Verdict verdict, String signature) {
        /** 소유자·액션·정규 요청과 범위를 검증 계약이 정한 순서로 직렬화한다. */
        String message() {
            return String.join("/", "novel/range/2", owner.name().toLowerCase(Locale.ROOT), action, requestHash,
                    range.root(), range.plan(), range.chain(), range.kind().name(), Long.toString(range.go()),
                    Long.toString(range.legacy()), Long.toString(range.joint()), verdict.name(),
                    Long.toString(range.until()));
        }
    }

    private record Phase(Range range, Map<ScopedNovelEvidence.Owner, Receipt> byOwner) {}
}
