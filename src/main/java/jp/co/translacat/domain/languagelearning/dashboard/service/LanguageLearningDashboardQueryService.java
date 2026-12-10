package jp.co.translacat.domain.languagelearning.dashboard.service;

import jp.co.translacat.domain.languagelearning.dashboard.dto.response.DashboardResponseDto;
import jp.co.translacat.domain.languagelearning.dashboard.port.OverviewGateway;
import jp.co.translacat.domain.languagelearning.listening.common.enums.ListeningTaskType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.LinkedHashMap;

/**
 * 외부 Controller/DTO는 보존하고 집계·기간·출처 판정은 LL에 위임한다.
 */
@Service
@RequiredArgsConstructor
public class LanguageLearningDashboardQueryService {
    private final OverviewGateway overview;

    /**
     * 사용자 ID와 선택한 기간·출처·듣기 유형으로 LL 대시보드를 조회한다.
     * 기간 기본값과 집계 범위는 LL에서 판정하며 원격 오류는 상위 호출자에 전달한다.
     */
    public DashboardResponseDto get(
            Long userId, LocalDate from, LocalDate to, String sourceValue, ListeningTaskType taskType) {
        var query = new LinkedHashMap<String, Object>();
        query.put("from", from);
        query.put("to", to);
        query.put("source", sourceValue);
        query.put("taskType", taskType);

        // 필터를 원격 계약의 이름으로 먼저 조립해 범위와 기본값 판정을 LL에 맡긴다.
        return overview.get(userId, "/dashboard", query, DashboardResponseDto.class);
    }
}
