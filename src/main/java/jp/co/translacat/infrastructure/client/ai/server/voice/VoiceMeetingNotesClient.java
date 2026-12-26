package jp.co.translacat.infrastructure.client.ai.server.voice;

import jp.co.translacat.global.config.AiServiceConnection;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import jp.co.translacat.domain.voice.model.VoiceMeetingNotes;
import jp.co.translacat.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Duration;

@Component
@RequiredArgsConstructor
public class VoiceMeetingNotesClient {
    private final WebClient webClient;
    private String aiServerUrl;
    private String aiServerApiKey;
    private boolean disconnected;

    // 연결 해제 시 이전 주소와 자격을 읽지 않고 요청 경계에서 실패하도록 설정한다.
    @Autowired
    void configureAi(Environment environment) {
        var connection = AiServiceConnection.shared(environment);
        aiServerUrl = connection.url();
        aiServerApiKey = connection.key();
        disconnected = !connection.enabled();
    }

    /**
     * 읽기 트랜잭션 밖에서 확정 원문을 내부 AI에 전달한다. 공급자 본문은 실패 응답에 포함하지 않는다.
     * @param snapshot 조회 시점에 확정된 발화
     * @return 생성 결과
     */
    public VoiceMeetingNotes.AiResult generate(VoiceMeetingNotes.Snapshot snapshot) {
        if (disconnected) {
            throw new BusinessException("Meeting notes unavailable.", "VOICE_MEETING_NOTES_FAILED");
        }

        // 세션 ID와 기존 번역을 제외하고 회의록에 필요한 원문만 전송한다.
        String base = aiServerUrl.endsWith("/") ? aiServerUrl.substring(0, aiServerUrl.length() - 1) : aiServerUrl;
        VoiceMeetingNotes.AiRequest body = new VoiceMeetingNotes.AiRequest(
                snapshot.targetLanguage(), snapshot.segments());

        try {
            VoiceMeetingNotes.AiResult result = webClient.post()
                    .uri(base + "/internal/v1/voice/meeting-notes")
                    .header("X-API-KEY", aiServerApiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(VoiceMeetingNotes.AiResult.class)
                    .block(Duration.ofSeconds(60));
            if (result != null) {
                return result;
            }
        } catch (WebClientResponseException error) {
            if (error.getStatusCode().value() == 429) {
                throw new BusinessException("Meeting notes are busy.", "VOICE_MEETING_NOTES_BUSY");
            }
            if (error.getStatusCode().value() == 504) {
                throw new BusinessException("Meeting notes timed out.", "VOICE_MEETING_NOTES_TIMEOUT");
            }
        } catch (RuntimeException error) {
            if (error.getCause() instanceof java.util.concurrent.TimeoutException) {
                throw new BusinessException("Meeting notes timed out.", "VOICE_MEETING_NOTES_TIMEOUT");
            }
        }
        throw new BusinessException("Meeting notes generation failed.", "VOICE_MEETING_NOTES_FAILED");
    }
}
