package jp.co.translacat.domain.novel.novel.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 상세 조회 전용이다. 사용자 JWT와 다른 난수 키로 방향, 시각, 호출 식별자, 본문을 함께 보호한다. */
final class DetailWire {
    static final String PATH = "/internal/v1/novel/detail";
    static final int LIMIT = 1024 * 1024;
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(com.fasterxml.jackson.databind.MapperFeature.ALLOW_COERCION_OF_SCALARS);
    private final SecretKeySpec key;

    record Query(long actor, String platform, String work, String language, String policy, Map<String, String> raw) {}
    record Result(Map<String, String> fields) {}

    // 비활성 경로에서는 생성하지 않는다. 잘못 구성한 활성 서비스는 시작할 수 없다.
    DetailWire(String secret) {
        if (secret == null || !secret.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("detail key");
        key = new SecretKeySpec(HexFormat.of().parseHex(secret), "HmacSHA256");
    }

    // 같은 바이트를 요청과 응답 양쪽에서 재사용하지 못하게 방향을 고정한다.
    String sign(String direction, String stamp, byte[] bytes) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(key);
        mac.update(("POST " + PATH + "\n" + direction + "\n" + stamp + "\n").getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(mac.doFinal(bytes));
    }

    // 시각과 난수 형식이 맞을 때만 실제 수신 바이트의 서명을 비교한다.
    boolean valid(String direction, String stamp, byte[] bytes, String signature) throws Exception {
        if (stamp == null || !stamp.matches("[0-9]{10}:[0-9a-f-]{36}")
                || bytes.length > LIMIT || signature == null || !signature.matches("[0-9a-f]{64}"))
            return false;
        long issued = Long.parseLong(stamp.substring(0, 10));
        return Math.abs(Instant.now().getEpochSecond() - issued) <= 10
                && MessageDigest.isEqual(HexFormat.of().parseHex(signature),
                        HexFormat.of().parseHex(sign(direction, stamp, bytes)));
    }
}
