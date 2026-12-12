package jp.co.translacat.domain.voice.service;

import jp.co.translacat.domain.voice.service.VoiceStaleSessionQueryService.StaleSession;
import jp.co.translacat.domain.voice.websocket.service.VoiceConnectionRegistry;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Service;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class VoiceHistoryCleanupService {
    private final VoiceStaleSessionQueryService staleSessionQueryService;
    private final VoiceSessionCommandService sessionCommandService;
    private final VoiceConnectionRegistry connectionRegistry;

    /**
     * 만료 검토 대상 Voice 세션의 상태와 저장 정책을 정리한다. DB 정리가 실패해도 해당 세션의 중계 소켓은 닫는다.
     */
    public void cleanupStaleSessions() {
        List<StaleSession> staleSessions = staleSessionQueryService.findStale();

        // 먼저 후보 목록을 얻고 각 세션의 활성 여부를 정리 트랜잭션에서 다시 확인한다.
        for (StaleSession session : staleSessions) {
            // Stale 상태와 미보관 삭제를 확정한 다음 소켓을 강제 종료한다.
            // 오래 멈춘 채널에는 다시 graceful drain을 기다릴 필요가 없다.
            try {
                sessionCommandService.cleanupStale(session.userId(), session.sessionId());
            } finally {
                connectionRegistry.forceCloseSession(session.sessionId());
            }

            log.info("Voice stale session cleaned sessionId={} saveTranscript={}", session.sessionId(),
                    session.saveTranscript());
        }
    }
}
