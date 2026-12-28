package jp.co.translacat.novel.infrastructure.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.novel.domain.NovelProblem;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.UUID;

/** 목차 검토 결과는 기존 episode 번역과 별도로 보존하고 같은 입력의 실행을 공유한다. */
public abstract class NovelTocStore {
    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    public NovelTocStore(JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.json = json;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record Claim(String key, String owner, Map<String, String> ready) {
        public boolean claimed() {
            return owner != null;
        }
    }

    /**
     * 동일한 목차 입력에 대해 한 호출만 새 작업을 선점하도록 DB에 등록한다.
     * @return 새 소유권, 또는 같은 키의 기존 완료 결과
     * @throws NovelProblem 선점된 실행이 진행 중이거나 이전 결과를 사용할 수 없을 때
     */
    public abstract Claim claim(String key, String work, String operation, String policy, String input);

    /**
     * 현재 실행이 소유한 목차 요청을 검증된 결과로 완료한다.
     * @param claim 작업 시작 시 발급받은 목차 키와 소유권
     * @param result 동일한 요청의 제목 생성 또는 교정 결과
     * @throws NovelProblem 소유권이 만료됐고 일치하는 완료 결과도 없을 때
     */
    public abstract void complete(Claim claim, Map<String, String> result);

    public abstract void fail(Claim claim, String code);

    public abstract String state(String key);

    public String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception invalid) {
            throw new NovelProblem("TOC_TRANSLATION_STATE_INVALID", 500);
        }
    }

    private Map<String, String> decode(String value) {
        try {
            return Map.copyOf(json.readValue(value, STRINGS));
        } catch (Exception invalid) {
            throw new NovelProblem("TOC_TRANSLATION_STATE_INVALID", 500);
        }
    }
}
