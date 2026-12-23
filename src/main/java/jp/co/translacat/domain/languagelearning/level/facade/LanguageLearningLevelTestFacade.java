package jp.co.translacat.domain.languagelearning.level.facade;

import jp.co.translacat.domain.languagelearning.level.dto.request.LevelAnswerRequestDto;
import jp.co.translacat.domain.languagelearning.level.dto.request.LevelTestStartRequestDto;
import jp.co.translacat.domain.languagelearning.level.dto.request.LevelSelfSelectRequestDto;
import jp.co.translacat.domain.languagelearning.level.dto.response.*;
import jp.co.translacat.domain.languagelearning.level.port.LevelTestGateway;
import jp.co.translacat.domain.languagelearning.listening.audio.model.ListeningAudioObject;
import jp.co.translacat.domain.languagelearning.profile.service.LevelTestBaselineBridge;
import jp.co.translacat.domain.languagelearning.support.LanguageLearningErrorCode;
import jp.co.translacat.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;

/**
 * 외부 URL/DTO는 유지하고 업무 처리와 저장은 LL로 전달한다. 긴 AI 호출 중 Core 트랜잭션을 열지 않는다.
 */
@Service
@RequiredArgsConstructor
public class LanguageLearningLevelTestFacade {
    private final LevelTestGateway gateway;
    private final LevelTestBaselineBridge baselineBridge;

    /**
     * LL의 테스트 상태와 직접 선택 가능 여부를 현재 언어의 성장 상태와 함께 반환한다.
     *
     * @param userId 인증된 사용자 ID
     * @return 현재 언어쌍의 레벨 테스트 상태
     */
    public LevelStatusResponseDto getStatus(Long userId) {
        // LL 상태 조회가 익일 예약 언어를 승격한 뒤 같은 현재 언어의 성장 상태를 읽는다.
        var value = gateway.status(userId);
        var state = baselineBridge.synchronize(userId);
        return new LevelStatusResponseDto(state == null ? value.profileState() : state,
                value.initialLevelTestCompleted(), value.recheckRecommended(), value.activeSessionId(),
                value.currentQuestionNumber(), value.baseLevelScore(), value.proficiencyBand(),
                value.selfSelectionAvailable());
    }

    public LevelSessionResponseDto start(Long userId, LevelTestStartRequestDto request) {
        return gateway.start(userId, request);
    }

    /** Core에 점수를 복제하지 않고 LL이 확정한 자기 선택 기준점을 반환한다. */
    public LevelSessionResponseDto selfSelect(Long userId, LevelSelfSelectRequestDto request) {
        return gateway.selfSelect(userId, request);
    }

    public LevelSessionResponseDto getSession(Long userId, Long sessionId) {
        return gateway.session(userId, sessionId);
    }

    public LevelQuestionResponseDto getCurrent(Long userId, Long sessionId) {
        return gateway.current(userId, sessionId);
    }

    public LevelAnswerResultResponseDto submit(
            Long userId, Long sessionId, Long itemId, LevelAnswerRequestDto request) {
        // LL이 소유 세션의 완료와 생성 당시 언어 기준점 저장을 함께 확정한다.
        // 현재 언어의 기준점 유무를 옛 세션의 완료 후조건으로 다시 사용하지 않는다.
        return gateway.submit(userId, sessionId, itemId, request);
    }

    /**
     * 사용자·세션·문항 ID로 녹음 답안을 LL에 제출하고 평가 결과를 반환한다.
     * 길이는 양의 밀리초 값, 녹음은 최대 10 MiB이며 같은 제출을 재시도할 때는 같은 키를 사용한다.
     * 입력이나 파일 읽기가 실패하면 {@code LEVEL_TEST_AUDIO_INVALID}로 처리한다.
     */
    public LevelAudioAnswerResultResponseDto submitAudio(
            Long userId, Long sessionId, Long itemId, MultipartFile audio, Integer durationMs, String key) {
        // 파일을 메모리로 읽기 전에 크기와 길이·키를 검증해 잘못된 입력이 LL로 넘어가지 않게 한다.
        if (audio == null || audio.isEmpty()
                || audio.getSize() > 10 * 1024 * 1024
                || durationMs == null || durationMs <= 0
                || key == null || key.isBlank()) {
            throw new BusinessException(
                    "녹음 크기와 길이, 재전송 키를 확인해 주세요.", LanguageLearningErrorCode.LEVEL_TEST_AUDIO_INVALID);
        }
        try {
            // 텍스트 제출과 같이 LL의 해당 세션 완료 계약을 그대로 보존한다.
            return gateway.submitAudio(userId, sessionId, itemId, audio.getBytes(),
                    audio.getContentType() == null ? "application/octet-stream" : audio.getContentType(), durationMs,
                    key);
        } catch (IOException error) {
            throw new BusinessException("녹음을 읽을 수 없습니다.", LanguageLearningErrorCode.LEVEL_TEST_AUDIO_INVALID);
        }
    }

    public LevelAnswerResultResponseDto retryEvaluation(Long userId, Long sessionId, Long itemId) {
        return gateway.retry(userId, sessionId, itemId);
    }

    public LevelTestResultResponseDto getResult(Long userId, Long sessionId) {
        // LL은 이 ID의 소유권과 COMPLETED 상태를 검사한다. 새 학습 언어의 INITIAL 상태와 독립된 옛 결과다.
        return gateway.result(userId, sessionId);
    }

    public List<LevelTestHistoryItemResponseDto> getHistory(Long userId) {
        return gateway.history(userId);
    }

    public LevelTestHistoryDetailResponseDto getHistoryDetail(Long userId, Long sessionId) {
        return gateway.detail(userId, sessionId);
    }

    public ListeningAudioObject getReferenceAudio(Long userId, Long itemId) {
        return audio(userId, itemId, "reference-audio");
    }

    public ListeningAudioObject getAnswerAudio(Long userId, Long itemId) {
        return audio(userId, itemId, "answer-audio");
    }

    public ListeningAudioObject getModelAnswerAudio(Long userId, Long itemId) {
        return audio(userId, itemId, "model-answer-audio");
    }

    private ListeningAudioObject audio(Long userId, Long itemId, String kind) {
        var value = gateway.audio(userId, itemId, kind);
        return new ListeningAudioObject("level-test:" + itemId, value.bytes(), value.contentType());
    }
}
