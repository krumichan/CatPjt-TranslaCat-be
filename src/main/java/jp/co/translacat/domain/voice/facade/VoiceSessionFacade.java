package jp.co.translacat.domain.voice.facade;

import jp.co.translacat.domain.voice.config.VoicePolicyProperties;
import jp.co.translacat.domain.voice.dto.request.VoiceSessionCreateRequestDto;
import jp.co.translacat.domain.voice.dto.request.VoiceSessionUpdateRequestDto;
import jp.co.translacat.domain.voice.dto.response.*;
import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.model.VoiceTranslationRetryContext;
import jp.co.translacat.domain.voice.service.*;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.domain.voice.websocket.service.VoiceConnectionRegistry;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.infrastructure.client.ai.server.voice.VoiceAiTranslationRetryClient;
import jp.co.translacat.infrastructure.client.ai.server.voice.dto.AiVoiceTranslationRetryResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Service
@RequiredArgsConstructor
public class VoiceSessionFacade {
    private final VoiceSessionCommandService sessionCommandService;
    private final VoiceSessionQueryService sessionQueryService;
    private final VoiceTranslationRetryQueryService retryQueryService;
    private final VoiceTranslationRetryCommandService retryCommandService;
    private final VoiceAiTranslationRetryClient aiTranslationRetryClient;
    private final VoiceWebSocketTicketService webSocketTicketService;
    private final VoiceConnectionRegistry connectionRegistry;
    private final VoicePolicyProperties policy;

    public VoiceSessionResponseDto create(Long userId, VoiceSessionCreateRequestDto request) {
        String sessionId = sessionCommandService.create(userId, request);

        return sessionQueryService.get(userId, sessionId);
    }

    public VoiceSessionResponseDto get(Long userId, String sessionId) {
        return sessionQueryService.get(userId, sessionId);
    }

    public VoiceSessionListResponseDto listHistory(Long userId, LocalDateTime cursor, Integer size) {
        return sessionQueryService.listHistory(userId, cursor, size);
    }

    public VoiceSegmentListResponseDto listSegments(Long userId, String sessionId, Long cursor, Integer size) {
        return sessionQueryService.listSegments(userId, sessionId, cursor, size);
    }

    public VoiceSessionResponseDto update(Long userId, String sessionId, VoiceSessionUpdateRequestDto request) {
        sessionCommandService.update(userId, sessionId, request);

        return sessionQueryService.get(userId, sessionId);
    }

    /**
     * 소유 세션의 종료를 시작하고 필요하면 모든 스트림의 확정을 기다린 뒤 세션을 정리한다.
     * @param userId 현재 사용자 ID
     * @param sessionId 종료할 Voice 세션
     * @return 종료가 확정된 세션 또는 이미 실패한 세션의 현재 응답
     * @throws BusinessException 이번 종료에서 채널 확정 결과를 잃었거나 중계 종료에 실패한 경우
     */
    public VoiceSessionResponseDto complete(Long userId, String sessionId) {
        boolean shouldFlush = sessionCommandService.startCompleting(userId, sessionId);

        // 종료를 시작한 요청만 소켓의 확정을 기다린다. 이전 종료 상태의 재호출은 DB 정리 단계로 바로 진행한다.
        if (shouldFlush) {
            flushConnections(userId, sessionId);
        }

        // 이미 종료된 세션도 미완료 문장을 정리하되 실패를 정상 완료로 바꾸지 않는다.
        boolean completed = sessionCommandService.finishCompletion(userId, sessionId);
        if (!completed) {
            connectionRegistry.forceCloseSession(sessionId);
            // 진행 중이던 이번 종료의 손실은 오류로 알린다. 실패 후 반복 정리는 FAILED 응답으로 확인한다.
            if (shouldFlush) {
                throw new BusinessException("A Voice channel closed without completing its final results.",
                        VoiceErrorCode.AI_CONNECTION_CLOSED);
            }
        }

        return sessionQueryService.get(userId, sessionId);
    }

    public void delete(Long userId, String sessionId) {
        sessionCommandService.delete(userId, sessionId);
    }

    public VoiceWebSocketTicketResponseDto issueWebSocketTicket(Long userId, String sessionId, VoiceChannel channel) {
        sessionQueryService.validateStreamAccess(userId, sessionId, channel);

        return new VoiceWebSocketTicketResponseDto(
                webSocketTicketService.issue(userId, sessionId, channel), policy.getWebsocketTicketTtlSeconds());
    }

    /**
     * 재시도가 가능한 소유 발화에 AI 번역을 요청한 뒤 같은 입력과 현재 상태를 비교해 결과를 저장한다.
     * @param userId Voice 세션 소유자
     * @param sessionId 해당 발화의 세션
     * @param segmentId 기존 번역을 다시 요청할 발화
     * @return 재시도 결과가 반영된 발화
     */
    public VoiceTranslationRetryResponseDto retryTranslation(Long userId, String sessionId, Long segmentId) {
        VoiceTranslationRetryContext context = retryQueryService.prepare(userId, sessionId, segmentId);
        // 발화와 언어 조건을 먼저 확인한 뒤 외부 호출한다. 응답은 준비 당시의 문맥을 다시 검사하는 저장 명령에 넘긴다.
        AiVoiceTranslationRetryResponse aiResponse = aiTranslationRetryClient.retry(sessionId, segmentId, context);
        VoiceSegmentResponseDto segment = retryCommandService.apply(userId, sessionId, segmentId, context, aiResponse);

        return new VoiceTranslationRetryResponseDto(segment);
    }

    // 모든 채널의 종료 확인을 정해진 기한까지만 기다린다. 실패·중단은 원래 세션의 실패 정리로 전달한다.
    private void flushConnections(Long userId, String sessionId) {
        try {
            connectionRegistry.closeSession(sessionId, "SESSION_COMPLETE")
                    .get(policy.getSessionCompleteTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failCompletion(userId, sessionId, e);
        } catch (ExecutionException | TimeoutException e) {
            failCompletion(userId, sessionId, e);
        } catch (RuntimeException e) {
            failCompletion(userId, sessionId, e);
        }
    }

    // 세션 상태와 미보관 녹취를 정리하고 연결을 끊은 뒤, 원래 실패 분류가 담긴 업무 예외를 던진다.
    private void failCompletion(Long userId, String sessionId, Throwable failure) {
        // DB의 terminal 상태/미보관 삭제를 먼저 확정해 늦은 Final 쓰기와 직렬화한다.
        // DB 정리에 실패해도 소켓과 준비 중인 AI 연결은 반드시 종료한다.
        try {
            sessionCommandService.fail(userId, sessionId);
        } finally {
            connectionRegistry.forceCloseSession(sessionId);
        }

        // 소켓/도메인 실패를 timeout으로 바꾸지 않고 HTTP 종료 응답에도 원래 코드를 보존한다.
        Throwable cause = failure;
        while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof BusinessException business && business.getErrorCode() != null
                && !business.getErrorCode().isBlank()) {
            throw business;
        }

        boolean timedOut = cause instanceof TimeoutException || cause instanceof InterruptedException;
        throw new BusinessException(
                timedOut ? "Timed out while flushing Voice streams." : "Failed while closing Voice streams.",
                timedOut ? VoiceErrorCode.COMPLETE_TIMEOUT : VoiceErrorCode.BE_INTERNAL_ERROR);
    }
}
