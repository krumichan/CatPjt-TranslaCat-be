package jp.co.translacat.domain.voice.dto.response;

import jp.co.translacat.domain.voice.enums.VoiceMode;
import jp.co.translacat.domain.voice.enums.VoiceProcessingMode;
import jp.co.translacat.domain.voice.enums.VoiceSessionStatus;
import jp.co.translacat.domain.voice.enums.VoiceSourceLanguageMode;

import java.time.LocalDateTime;
import java.util.List;

public record VoiceSessionResponseDto(String id, VoiceMode mode, VoiceSourceLanguageMode sourceLanguageMode,
        String targetLanguage, boolean saveTranscript, VoiceSessionStatus status, String title, long processedAudioMs,
        LocalDateTime createdAt, LocalDateTime startedAt, LocalDateTime completedAt,
        List<VoiceChannelResponseDto> channels, VoiceProcessingMode processingMode) {
    /** 旧形式の結果には保存された処理経路がない。 */
    public VoiceSessionResponseDto(String id, VoiceMode mode, VoiceSourceLanguageMode sourceLanguageMode,
            String targetLanguage, boolean saveTranscript, VoiceSessionStatus status, String title,
            long processedAudioMs, LocalDateTime createdAt, LocalDateTime startedAt,
            LocalDateTime completedAt, List<VoiceChannelResponseDto> channels) {
        this(id, mode, sourceLanguageMode, targetLanguage, saveTranscript, status, title,
                processedAudioMs, createdAt, startedAt, completedAt, channels, null);
    }
}
