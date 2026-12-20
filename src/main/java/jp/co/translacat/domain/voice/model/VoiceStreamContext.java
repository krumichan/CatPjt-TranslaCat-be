package jp.co.translacat.domain.voice.model;

import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceMode;
import jp.co.translacat.domain.voice.enums.VoiceSourceLanguageMode;
import jp.co.translacat.domain.voice.support.VoiceMeetingLanguages;

import java.util.List;

/** 세션을 재연결할 때도 최초 선택한 순서를 한 번만 복원해 미리보기마다 정책을 파싱하지 않는다. */
public record VoiceStreamContext(Long userId, String sessionId, VoiceChannel channel, String connectionId,
        VoiceMode mode, VoiceSourceLanguageMode sourceLanguageMode, String manualSourceLanguage,
        String lastLockedLanguage, String targetLanguage, String policySnapshot, long sequenceOffset,
        List<String> meetingLanguages) {
    /** 세션 정책에서 회의 언어를 검증하며 기존 단방향 세션은 빈 목록으로 유지한다. */
    public VoiceStreamContext(Long userId, String sessionId, VoiceChannel channel, String connectionId,
            VoiceMode mode, VoiceSourceLanguageMode sourceLanguageMode, String manualSourceLanguage,
            String lastLockedLanguage, String targetLanguage, String policySnapshot, long sequenceOffset) {
        this(userId, sessionId, channel, connectionId, mode, sourceLanguageMode, manualSourceLanguage,
                lastLockedLanguage, targetLanguage, policySnapshot, sequenceOffset,
                VoiceMeetingLanguages.fromSnapshot(policySnapshot, sourceLanguageMode, targetLanguage));
    }
}
