package jp.co.translacat.domain.languagelearning.practice.port;

import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.domain.languagelearning.common.enums.PracticeDomain;
import jp.co.translacat.domain.languagelearning.practice.dto.request.PracticeAnswerSubmitRequestDto;
import jp.co.translacat.domain.languagelearning.practice.dto.response.*;

import java.util.List;

/**
 * Core는 인증된 사용자와 요청만 전달하고 Practice 업무 상태는 LL이 소유한다.
 */
public interface PracticeGateway {
    /** 소유한 독해 문항의 복습 자료를 읽거나 허용된 보조 작업을 요청한다. */
    JsonNode readingStudy(Long userId, Long setId, Long questionId, ReadingStudyAction action);

    enum ReadingStudyAction { GET, FURIGANA, TRANSLATIONS }

    PracticeSetResponseDto today(Long userId, PracticeDomain domain, String mode);

    PracticeSetResponseDto get(Long userId, Long setId);

    PracticeSetResponseDto retry(Long userId, Long setId);

    List<PracticeTodayModeStatusResponseDto> statuses(Long userId, PracticeDomain domain);

    List<PracticeModeAvailabilityResponseDto> availability(Long userId);

    PracticeAnswerResultResponseDto answer(Long userId, Long questionId, PracticeAnswerSubmitRequestDto request);

    VocabularyMasterySummaryResponseDto mastery(Long userId);
}
