package jp.co.translacat.domain.languagelearning.history.service;

import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.domain.languagelearning.common.enums.LearningSource;
import jp.co.translacat.domain.languagelearning.dashboard.port.OverviewGateway;
import jp.co.translacat.domain.languagelearning.history.dto.response.LearningHistoryDetailResponseDto;
import jp.co.translacat.domain.languagelearning.history.dto.response.LearningHistoryItemResponseDto;
import jp.co.translacat.domain.languagelearning.listening.common.enums.ListeningTaskType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 이력의 출처 선택·정렬·상태·소유권과 원본 조회는 LL이 처리한다.
 */
@Service
@RequiredArgsConstructor
public class LearningHistoryQueryService {
    private final OverviewGateway overview;

    /**
     * 사용자의 학습 근거를 필터·정책 버전·페이지 커서로 조회해 LL의 JSON 응답을 반환한다.
     * 필터와 커서 해석, 결과 소유권 검사는 원격 조회에서 수행한다.
     */
    public JsonNode getEvidence(Long userId, String source, String learningLanguage, String from, String to,
            String resultKind, String policyVersion, String cursor, String limit) {
        // 필터·페이지·정책의 유효성 및 기본값은 결과 소유자인 LL이 결정한다.
        var query = new LinkedHashMap<String, Object>();
        query.put("source", source);
        query.put("learningLanguage", learningLanguage);
        query.put("from", from);
        query.put("to", to);
        query.put("resultKind", resultKind);
        query.put("policyVersion", policyVersion);
        query.put("cursor", cursor);
        query.put("limit", limit);

        return overview.get(userId, "/evidence", query, JsonNode.class);
    }

    public List<LearningHistoryItemResponseDto> getHistory(
            Long userId, LearningSource source, String period, String status) {
        return getHistory(userId, source, period, status, null);
    }

    /**
     * 사용자의 학습 출처·기간·상태와 선택적 듣기 유형을 LL에 전달하고 이력 목록을 돌려준다.
     * 이력의 정렬과 필터 기본값은 원격 서비스의 결과를 따른다.
     */
    public List<LearningHistoryItemResponseDto> getHistory(
            Long userId, LearningSource source, String period, String status, ListeningTaskType taskType) {
        var query = new LinkedHashMap<String, Object>();
        query.put("source", source);
        query.put("period", period);
        query.put("status", status);
        query.put("taskType", taskType);

        // 이력 목록은 필터를 모아 한 번 조회한다. 생략한 항목은 LL이 기본값으로 처리한다.
        return overview.list(userId, "/history", query, LearningHistoryItemResponseDto.class);
    }

    public LearningHistoryDetailResponseDto getDetail(Long userId, String activityId) {
        return overview.get(userId, "/history/" + activityId, Map.of(), LearningHistoryDetailResponseDto.class);
    }
}
