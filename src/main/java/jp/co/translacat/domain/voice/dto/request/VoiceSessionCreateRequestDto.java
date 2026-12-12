package jp.co.translacat.domain.voice.dto.request;

import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceMode;
import jp.co.translacat.domain.voice.enums.VoiceProcessingMode;
import jp.co.translacat.domain.voice.enums.VoiceSourceLanguageMode;

import java.util.Map;

public record VoiceSessionCreateRequestDto(VoiceMode mode, VoiceSourceLanguageMode sourceLanguageMode,
        String targetLanguage, Boolean saveTranscript, Map<VoiceChannel, String> manualSourceLanguages,
        VoiceProcessingMode processingMode) {
    /** 以前の呼び出しは実時間字幕を使う。 */
    public VoiceSessionCreateRequestDto(VoiceMode mode, VoiceSourceLanguageMode sourceLanguageMode,
            String targetLanguage, Boolean saveTranscript, Map<VoiceChannel, String> manualSourceLanguages) {
        this(mode, sourceLanguageMode, targetLanguage, saveTranscript, manualSourceLanguages, null);
    }
}
