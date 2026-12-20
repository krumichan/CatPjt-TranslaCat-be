package jp.co.translacat.domain.voice.mapper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.voice.dto.response.VoiceChannelResponseDto;
import jp.co.translacat.domain.voice.dto.response.VoiceSegmentResponseDto;
import jp.co.translacat.domain.voice.dto.response.VoiceSessionResponseDto;
import jp.co.translacat.domain.voice.entity.VoiceSegment;
import jp.co.translacat.domain.voice.entity.VoiceSession;
import jp.co.translacat.domain.voice.entity.VoiceSessionChannel;
import jp.co.translacat.domain.voice.enums.VoiceProcessingMode;
import jp.co.translacat.domain.voice.support.VoiceMeetingLanguages;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
public class VoiceResponseMapper {
    private final ObjectMapper objectMapper;

    /**
     * 조회 권한이 확인된 세션과 호출자가 조회한 채널을 이력 응답으로 변환한다.
     * @param session 조회할 음성 세션
     * @param channels 응답에 포함할 채널 목록이며 전달 순서를 유지한다
     * @return 세션 요약과 채널별 상태
     */
    public VoiceSessionResponseDto toSessionResponse(VoiceSession session, List<VoiceSessionChannel> channels) {
        return new VoiceSessionResponseDto(session.getId(), session.getMode(), session.getSourceLanguageMode(),
                session.getTargetLanguage(), session.isSaveTranscript(), session.getStatus(), session.getTitle(),
                session.getProcessedAudioMs(), session.getCreatedAt(), session.getStartedAt(), session.getCompletedAt(),
                channels.stream().map(this::toChannelResponse).toList(),
                VoiceProcessingMode.fromSnapshot(session.getPolicySnapshot()),
                VoiceMeetingLanguages.fromSnapshot(session.getPolicySnapshot(),
                        session.getSourceLanguageMode(), session.getTargetLanguage()));
    }

    /**
     * 채널의 연결 상태와 언어 선택 상태를 응답 값으로 복사한다.
     * @param channel 호출자가 조회한 세션 채널
     * @return 채널별 상태와 재연결 횟수
     */
    public VoiceChannelResponseDto toChannelResponse(VoiceSessionChannel channel) {
        return new VoiceChannelResponseDto(channel.getChannel(), channel.getStatus(), channel.getManualSourceLanguage(),
                channel.getLastLockedLanguage(), channel.getReconnectCount());
    }

    /**
     * 조회 권한이 확인된 발화의 이력과 처리 시간 정보를 API 값으로 변환한다.
     * @param segment 조회할 세션의 발화
     * @return 원문, 번역 상태, 읽기 토큰과 처리 시간
     */
    public VoiceSegmentResponseDto toSegmentResponse(VoiceSegment segment) {
        return new VoiceSegmentResponseDto(segment.getId(), segment.getChannel(), segment.getUtteranceKey(),
                segment.getUtteranceSequence(), segment.getStartedAtOffsetMs(), segment.getEndedAtOffsetMs(),
                segment.getSpeechDurationMs(), segment.getStatus(), segment.getDetectedLanguage(),
                segment.getLanguageConfidence(), segment.getLockedLanguage(), segment.getSourceText(),
                readJson(segment.getSourceReadingTokens()), segment.getTargetLanguage(), segment.getTranslatedText(),
                segment.isTranslationSkipped(), segment.getErrorCode(), segment.getRetryCount(),
                segment.getEndpointingMs(), segment.getSttFinalizeMs(), segment.getTranslationMs(),
                segment.getAiTotalAfterSpeechMs(), segment.getBeRelayAndPersistMs(), segment.getTotalAfterSpeechMs());
    }

    // 저장된 읽기 JSON을 응답 노드로 복원한다. 누락되거나 파싱할 수 없으면 빈 배열로 제공한다.
    private JsonNode readJson(String value) {
        if (value == null || value.isBlank()) {
            return objectMapper.createArrayNode();
        }

        // 기존 데이터도 읽을 수 있도록 저장 문자열을 파싱하고 손상된 값 때문에 발화 응답 전체가 실패하지 않게 한다.
        try {
            return objectMapper.readTree(value);
        } catch (Exception ignored) {
            return objectMapper.createArrayNode();
        }
    }
}
