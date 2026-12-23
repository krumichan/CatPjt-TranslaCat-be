package jp.co.translacat.domain.novel.episode.respository;

import jp.co.translacat.domain.novel.episode.entity.EpisodeContent;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.core.namedparam.SqlParameterSourceUtils;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
@RequiredArgsConstructor
public class EpisodeContentRepositoryImpl implements EpisodeContentBatchRepository {
    private final NamedParameterJdbcTemplate namedParameterJdbcTemplate;

    /**
     * 회차의 본문 조각을 순번과 감사 정보가 포함된 행으로 한꺼번에 추가한다.
     * @param contents 저장된 회차 참조를 포함한 본문 조각. 비어 있으면 SQL을 실행하지 않는다.
     */
    @Override
    public void batchInsertAll(List<EpisodeContent> contents) {
        if (contents.isEmpty())
            return;


        // 입력을 행별로 바인딩해 하나의 JDBC 배치로 제출한다. 호출부가 저장 트랜잭션을 관리한다.
        String sql = """
                INSERT INTO episode_content (
                    episode_id, sequence, content, content_ja, content_ko,
                    created_at, updated_at, created_by, updated_by
                ) VALUES (
                    :episode.id, :sequence, :content, :contentJa, :contentKo,
                    NOW(), NOW(), :createdBy, :updatedBy
                )
                """;

        SqlParameterSource[] batch = SqlParameterSourceUtils.createBatch(contents);

        namedParameterJdbcTemplate.batchUpdate(sql, batch);
    }

    /**
     * 기존 본문의 일본어 표시와 수정 감사 정보만 일괄 갱신한다.
     * @param contents 갱신할 행 ID와 표시용 일본어를 포함한 본문 조각
     */
    @Override
    public void batchUpdateAll(List<EpisodeContent> contents) {
        if (contents.isEmpty())
            return;


        // 기존 행을 ID로 지정하므로 저장된 한국어 번역과 순번을 유지한다.
        String sql = """
                UPDATE episode_content
                SET
                    content_ja = :contentJa,
                    updated_at = NOW(),
                    updated_by = :updatedBy
                WHERE id = :id
                """;

        SqlParameterSource[] batch = SqlParameterSourceUtils.createBatch(contents);

        namedParameterJdbcTemplate.batchUpdate(sql, batch);
    }
}
