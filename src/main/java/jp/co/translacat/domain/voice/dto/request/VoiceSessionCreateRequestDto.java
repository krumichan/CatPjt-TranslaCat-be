package jp.co.translacat.domain.voice.dto.request;

import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceMode;
import jp.co.translacat.domain.voice.enums.VoiceProcessingMode;
import jp.co.translacat.domain.voice.enums.VoiceSourceLanguageMode;

import java.util.List;
import java.util.Map;

/** 자동 감지 시 회의 언어를 번역 우선순위대로 받는다. 생략하면 기존 단방향 설정을 사용한다. */
public record VoiceSessionCreateRequestDto(VoiceMode mode, VoiceSourceLanguageMode sourceLanguageMode,
        String targetLanguage, Boolean saveTranscript, Map<VoiceChannel, String> manualSourceLanguages,
        VoiceProcessingMode processingMode, List<String> meetingLanguages) {
    /** 기존 호출은 처리 모드를 유지하며 회의 언어를 지정하지 않는다. */
    public VoiceSessionCreateRequestDto(VoiceMode mode, VoiceSourceLanguageMode sourceLanguageMode,
            String targetLanguage, Boolean saveTranscript, Map<VoiceChannel, String> manualSourceLanguages,
            VoiceProcessingMode processingMode) {
        this(mode, sourceLanguageMode, targetLanguage, saveTranscript, manualSourceLanguages, processingMode, null);
    }

    /** 以前の呼び出しは実時間字幕を使う。 */
    public VoiceSessionCreateRequestDto(VoiceMode mode, VoiceSourceLanguageMode sourceLanguageMode,
            String targetLanguage, Boolean saveTranscript, Map<VoiceChannel, String> manualSourceLanguages) {
        this(mode, sourceLanguageMode, targetLanguage, saveTranscript, manualSourceLanguages, null);
    }
}
