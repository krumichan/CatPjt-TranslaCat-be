package catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.novel.infrastructure.persistence.NovelTocStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Map;

/** 기존 목차 호출의 인코딩과 오류 계약을 유지한다. 연결이 없는 경우 기동을 거부한다. */
public class RemoteToc extends NovelTocStore {
    private final CatalogClient reader;
    private final CatalogClient writer;

    // 원래 ObjectMapper를 사용하여 기존 캐시 키를 보존한다.
    RemoteToc(JdbcTemplate core, ObjectMapper json, PlatformTransactionManager tx,
            CatalogClient reader, CatalogClient writer) {
        super(core, json, tx);
        this.reader = java.util.Objects.requireNonNull(reader);
        this.writer = java.util.Objects.requireNonNull(writer);
    }

    @Override
    public Claim claim(String key, String work, String operation, String policy, String input) {
        var result = writer.call(Map.of("op", "claim", "key", key, "operation", operation,
                "input", input, "work", work, "policy", policy));
        return CatalogWire.JSON.convertValue(result, Claim.class);
    }

    @Override
    public String state(String key) {
        return reader.call(Map.of("op", "state", "key", key)).textValue();
    }

    @Override
    public void complete(Claim claim, Map<String, String> result) {
        writer.call(Map.of("op", "complete", "owner", claim.owner(), "key", claim.key(), "result", result));
    }

    @Override
    public void fail(Claim claim, String code) {
        writer.call(Map.of("op", "fail", "owner", claim.owner(), "key", claim.key(),
                "code", code == null ? "TOC_TRANSLATION_FAILED" : code));
    }
}
