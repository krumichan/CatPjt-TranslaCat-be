package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.security.PublicKey;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** LiveRoster의 두 실제 단계에서 받은 범위와 서명을 Core 검증 형태로 옮긴다. */
final class LiveRosterChannel implements VerifiedNovelScopeSource.Channel {
    private final ObjectMapper json = new ObjectMapper();
    private final Map<ScopedNovelEvidence.Owner, PublicKey> rangeKeys;
    private final PublicKey completionKey;
    private final Transport transport;

    /** 키는 별도 승인된 설치 설정에서 주입한다. 조회 응답에서는 공개키도 수락하지 않는다. */
    LiveRosterChannel(Map<ScopedNovelEvidence.Owner, PublicKey> rangeKeys, PublicKey completionKey,
            Transport transport) {
        this.rangeKeys = Map.copyOf(rangeKeys);
        this.completionKey = java.util.Objects.requireNonNull(completionKey);
        this.transport = java.util.Objects.requireNonNull(transport);
        if (!this.rangeKeys.keySet().equals(Set.of(ScopedNovelEvidence.Owner.values()))
                || Set.copyOf(this.rangeKeys.values()).size() != this.rangeKeys.size()) {
            throw new IllegalArgumentException("Invalid live roster keys");
        }
    }

    @Override
    public Map<ScopedNovelEvidence.Owner, PublicKey> rangeAuthorities() {
        return rangeKeys;
    }

    @Override
    public PublicKey goCompletionAuthority() {
        return completionKey;
    }

    /** 준비를 독립 승인자로 확인하는 실제 전송에만 위임한다. */
    @Override
    public boolean readyForAdmission() {
        return transport.readyForAdmission();
    }

    /** 두 단계별 원래 범위·체인·기한을 복원한다. 현재 권한 창의 생성과 확정은 전송이 소유한다. */
    @Override
    public VerifiedNovelScopeSource.Frames read(NovelSettlement.Claim claim, String scope) {
        try {
            Round round = transport.current(claim, scope);
            if (round == null || !scope.equals(round.freeze().scope()) || !scope.equals(round.confirm().scope())
                    || round.freeze().request().equals(round.confirm().request())
                    || !round.freeze().completion().isEmpty() || round.confirm().completion().isEmpty()
                    || round.confirm().completion().length() > 2048
                    || round.freeze().epoch() != round.confirm().epoch()
                    || !completionEpoch(round.confirm())) {
                return null;
            }
            return new VerifiedNovelScopeSource.Frames(receipts("freeze", round.freeze()),
                    receipts("confirm", round.confirm()), round.confirm().completion());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception unavailable) {
            return null;
        }
    }

    // Go 원장이 반환한 현재 epoch와 실제 완료 헤더의 epoch도 일치해야 한다.
    // 헤더의 정규 바이트·서명·체인·요청 확인은 기존 Core 검증기가 별도로 수행한다.
    private boolean completionEpoch(Phase phase) throws java.io.IOException {
        String[] parts = phase.completion().split("\\.", -1);
        if (parts.length != 2) {
            return false;
        }
        var tuple = json.readTree(Base64.getUrlDecoder().decode(parts[0]));
        return tuple != null && tuple.isArray() && tuple.size() == 7 && tuple.get(4).isIntegralNumber()
                && tuple.get(4).canConvertToLong() && tuple.get(4).longValue() == phase.epoch();
    }

    // 두 단계의 별도 체인과 시각을 유지한다. 누락된 역할을 빈 결론으로 만들어 내지 않는다.
    private List<NovelRangeProofVerifier.Receipt> receipts(String action, Phase phase) {
        var kind = ScopedNovelEvidence.Scope.valueOf(phase.kind());
        if (phase.go() < 0 || phase.legacy() < 0 || phase.joint() < 0 || phase.go() > 640 || phase.legacy() > 640
                || phase.joint() > Math.min(phase.go(), phase.legacy())
                || phase.go() + phase.legacy() - phase.joint() > 640 || phase.epoch() <= 0
                || !phase.seals().keySet().equals(Set.of("Go", "Legacy", "Object", "Spool"))) {
            throw new IllegalArgumentException("Invalid live proof");
        }
        var range = new NovelRangeProofVerifier.Range(phase.root(), phase.plan(), phase.chain(), kind, phase.go(),
                phase.legacy(), phase.joint(), phase.until());
        return rangeKeys.keySet().stream().map(owner -> {
            boolean work = switch (owner) {
                case GO -> phase.go() > 0;
                case LEGACY -> phase.legacy() > 0;
                case OBJECT, SPOOL -> phase.go() > 0 || phase.legacy() > 0;
            };
            var verdict = !work ? NovelRangeProofVerifier.Verdict.VERIFIED_EMPTY
                    : "freeze".equals(action) ? NovelRangeProofVerifier.Verdict.FROZEN
                            : NovelRangeProofVerifier.Verdict.SETTLED;
            String role = owner.name().substring(0, 1) + owner.name().substring(1).toLowerCase(Locale.ROOT);
            return new NovelRangeProofVerifier.Receipt(owner, action, phase.request(), range, verdict,
                    phase.seals().get(role));
        }).toList();
    }

    interface Transport {
        /** 현재 작업의 두 단계를 승인된 권한 창에서 받는다. 로컬 파일·계정 DB에서 재구성하지 않는다. */
        Round current(NovelSettlement.Claim claim, String scope) throws Exception;

        /** 기존 시험 또는 단순 읽기용 구현은 운영 접수를 명시적으로 열 수 없다. */
        default boolean readyForAdmission() {
            return false;
        }
    }

    record Phase(String scope, String request, String root, String plan, String chain, String kind, String completion,
                 long go, long legacy, long joint, long epoch, long until, Map<String, String> seals) {}

    record Round(Phase freeze, Phase confirm) {}
}
