package catalog;

import java.time.Instant;
import java.util.Map;

/** 기존 서명 통신에서 감사 전용 키만 받는 전송 포트다. */
public final class CatalogSettlement {
    private final CatalogClient client;

    /** 루프백 소유자에게만 요청한다. */
    public CatalogSettlement(int port, String key) {
        client = new CatalogClient(port,"erase",key);
    }

    /** 소유자가 커밋한 영속 증거만 반환한다. 배출 중이거나 승인 범위가 없으면 보류한다. */
    public String confirm(long actor, String operation, Instant cutoff, String identity, String generation,
                          String lease, long until, String binding) {
        var proof = client.call(Map.of("op","settle","actor",actor,"operation",operation,
                "cutoff",cutoff.toString(),"identity",identity,"generation",generation,"lease",lease,"until",until));
        if (!proof.path("ready").asBoolean() || !lease.equals(proof.path("lease").textValue())
                || !binding.equals(proof.path("binding").textValue()) || proof.path("until").longValue()!=until
                || until<=System.currentTimeMillis()) {
            return null;
        }
        String result = proof.path("receipt").textValue();
        return result != null && result.matches("[0-9a-f]{64}") ? result : null;
    }
}
