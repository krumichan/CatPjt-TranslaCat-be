package jp.co.translacat.infrastructure.languagelearning.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.domain.languagelearning.common.enums.PracticeDomain;
import jp.co.translacat.domain.languagelearning.practice.dto.request.PracticeAnswerSubmitRequestDto;
import jp.co.translacat.domain.languagelearning.practice.dto.response.*;
import jp.co.translacat.domain.languagelearning.practice.model.PracticeReportSnapshot;
import jp.co.translacat.domain.languagelearning.practice.port.PracticeGateway;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningPracticeClient;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningServiceException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;

@Component
@Primary
public class RemotePracticeGateway implements PracticeGateway {
    private final ObjectProvider<LanguageLearningPracticeClient> clients;

    public RemotePracticeGateway(ObjectProvider<LanguageLearningPracticeClient> clients) {
        this.clients = clients;
    }

    // LL의 읽기 연습과 어휘 성취도 처리에 사용할 클라이언트를 반환한다. 연결을 비활성화한 배포에서는 503 예외를 던진다.
    private LanguageLearningPracticeClient client() {
        var client = clients.getIfAvailable();

        // 설정된 원격 연결이 없으면 여기서 실패해 원격 작업이 시작되지 않도록 한다.
        if (client == null)
            throw new LanguageLearningServiceException(HttpStatus.SERVICE_UNAVAILABLE, "LL_PRACTICE_REMOTE_DISABLED",
                    "Reading 서비스 연결이 비활성화되어 있습니다.");
        return client;
    }

    @Override
    public PracticeSetResponseDto today(Long userId, PracticeDomain domain, String mode) {
        return client().today(userId, domain, mode);
    }

    @Override
    public PracticeSetResponseDto get(Long userId, Long setId) {
        return client().get(userId, setId);
    }

    @Override
    public PracticeSetResponseDto retry(Long userId, Long setId) {
        return client().retry(userId, setId);
    }

    @Override
    public List<PracticeTodayModeStatusResponseDto> statuses(Long userId, PracticeDomain domain) {
        return client().statuses(userId, domain);
    }

    @Override
    public List<PracticeModeAvailabilityResponseDto> availability(Long userId) {
        return client().availability(userId);
    }

    @Override
    public PracticeAnswerResultResponseDto answer(
            Long userId, Long questionId, PracticeAnswerSubmitRequestDto request) {
        return client().answer(userId, questionId, request);
    }

    /** 독해 도움 요청은 검증된 LL 클라이언트에만 위임한다. */
    @Override
    public JsonNode readingStudy(Long userId, Long setId, Long questionId, ReadingStudyAction action) {
        return client().readingStudy(userId, setId, questionId, action);
    }

    @Override
    public VocabularyMasterySummaryResponseDto mastery(Long userId) {
        return client().mastery(userId);
    }

    public PracticeReportSnapshot report(Long userId, LocalDate from, LocalDate to) {
        return client().report(userId, from, to);
    }
}
