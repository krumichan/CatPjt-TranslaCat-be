package jp.co.translacat.domain.user.deletion;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** 다섯 가지 소설 범위를 판정하는 내부 증거 경계다. 기존 OV2 또는 freeze 전송 형식을 바꾸지 않는다. */
interface ScopedNovelEvidence {
    /**
     * 각 소유자의 독립된 승인 키와 요청 용도로 검증한 결과를 돌려준다.
     * 네 역할 가운데 어느 하나의 권한·결과·호출이 빠지면 null을 반환한다.
     */
    Result confirmed(NovelSettlement.Claim claim);

    /** 두 원본이 함께 있어도 교집합의 유무를 구분한다. 불확실한 분류에는 완료 경로가 없다. */
    enum Scope { EMPTY, LEGACY_ONLY, GO_ONLY, JOINT, DISJOINT, UNKNOWN }

    enum Owner { LEGACY, GO, OBJECT, SPOOL }

    enum Conclusion { VERIFIED_EMPTY, COMPLETED, UNRESOLVED }

    /** Owner 증명을 이미 거친 동결 범위의 Core 로컬 결속이다. 위치 수는 증인 수와 별개다. */
    record Plan(NovelSettlement.Claim claim, Scope scope, String manifest, long go, long legacy, long joint) {
        /** 범위와 원본 계획을 합쳐 같은 작업에서 계속 사용하는 지문을 만든다. */
        String frozen(NovelSettlement.Claim current) {
            if (scope == null || scope == Scope.UNKNOWN || scope != classify(go, legacy, joint)
                    || !current.equals(claim) || !digest(manifest)) {
                return null;
            }
            return DeletionTokens.hash(manifest + "/" + scope + "/" + go + "/" + legacy + "/" + joint);
        }
    }

    /** 이 객체는 소유자별 실제 검증을 끝낸 뒤 내부 어댑터만 생성한다. 원본 경로나 키는 들지 않는다. */
    record Verified(Owner owner, NovelSettlement.Claim claim, String manifest, Conclusion conclusion,
                    Instant deadline, String receiptFingerprint) {}

    record Result(Plan plan, List<Verified> proofs, long epoch) {
        /** 구 검증 어댑터는 기존 완료 경로에서만 사용할 수 있다. */
        Result(Plan plan, List<Verified> proofs) {
            this(plan, proofs, 0);
        }

        /** 동일 계획에 대해 명시적으로 빈 소유자와 실제 작업을 완료한 소유자의 증명을 구분한다. */
        Valid checked(NovelSettlement.Claim current) {
            String frozen = plan == null ? null : plan.frozen(current);
            if (frozen == null || proofs == null) {
                return null;
            }
            var expected = Map.of(
                    Owner.LEGACY, expected(plan.legacy() > 0),
                    Owner.GO, expected(plan.go() > 0),
                    Owner.OBJECT, expected(plan.scope() != Scope.EMPTY),
                    Owner.SPOOL, expected(plan.scope() != Scope.EMPTY));
            var observed = new EnumMap<Owner, Verified>(Owner.class);
            Instant cutoff = Instant.ofEpochMilli(current.deadline());
            for (var proof : proofs) {
                if (proof == null || proof.owner() == null || proof.deadline() == null
                        || !current.equals(proof.claim()) || !plan.manifest().equals(proof.manifest())
                        || !digest(proof.receiptFingerprint()) || proof.conclusion() != expected.get(proof.owner())
                        || !Instant.now().isBefore(proof.deadline()) || proof.deadline().toEpochMilli() > current.deadline()
                        || observed.putIfAbsent(proof.owner(), proof) != null) {
                    return null;
                }
                if (proof.deadline().isBefore(cutoff)) {
                    cutoff = proof.deadline();
                }
            }
            if (!observed.keySet().equals(expected.keySet())) {
                return null;
            }
            // 역할과 목적이 바뀌거나 정확한 빈 결론이 사라졌을 때도 새 증명으로 취급한다.
            var canonical = new StringBuilder(plan.manifest()).append('/').append(plan.scope());
            observed.forEach((role, proof) -> canonical.append('/').append(role).append('/')
                    .append(proof.conclusion()).append('/').append(proof.receiptFingerprint()));
            return new Valid(frozen, DeletionTokens.hash(canonical.toString()), cutoff);
        }
    }

    record Valid(String manifest, String evidence, Instant deadline) {}

    /** 승인된 양쪽 위치와 교집합을 대조한다. 표본 수와 증인 개수는 이 판단에 사용하지 않는다. */
    static Scope classify(long go, long legacy, long joint) {
        if (go < 0 || legacy < 0 || joint < 0 || joint > Math.min(go, legacy)) {
            return Scope.UNKNOWN;
        }
        if (go == 0 || legacy == 0) {
            if (go > 0) {
                return Scope.GO_ONLY;
            }
            return legacy > 0 ? Scope.LEGACY_ONLY : Scope.EMPTY;
        }
        return joint > 0 ? Scope.JOINT : Scope.DISJOINT;
    }

    // 빈 결과는 명시적으로 검증한 결과에만 할당한다.
    private static Conclusion expected(boolean hasWork) {
        return hasWork ? Conclusion.COMPLETED : Conclusion.VERIFIED_EMPTY;
    }

    private static boolean digest(String value) {
        return value != null && value.matches("[0-9a-f]{64}") && !value.equals("0".repeat(64));
    }
}
