package jp.co.translacat.domain.languagelearning.setting.dto.response;

import jp.co.translacat.domain.languagelearning.listening.common.enums.ListeningTaskType;

import java.time.LocalDate;
import java.util.List;

public record UserSettingResponseDto(String originLanguage, String learningLanguage, String feedbackLanguage,
        String timezone, int dailySentenceCount, int dailySpeakingGoalMinutes, String speakingVoiceId,
        String speakingPlaybackSpeed, int dailyListeningGoalCount, List<ListeningTaskType> defaultListeningTaskTypes,
        String pendingOriginLanguage, String pendingLearningLanguage, String pendingFeedbackLanguage,
        String pendingTimezone, Integer pendingDailySentenceCount, Integer pendingDailySpeakingGoalMinutes,
        Integer pendingDailyListeningGoalCount, LocalDate pendingEffectiveDate, int minDailySentenceCount,
        int maxDailySentenceCount, int minDailySpeakingGoalMinutes, int maxDailySpeakingGoalMinutes,
        int minDailyListeningGoalCount, int maxDailyListeningGoalCount, boolean configured, String listeningVoiceId) {
    /** LL 이전 응답과 설정 snapshot은 리스닝 음성 필드 없이도 만들 수 있다. */
    public UserSettingResponseDto(String originLanguage, String learningLanguage, String feedbackLanguage,
            String timezone, int dailySentenceCount, int dailySpeakingGoalMinutes, String speakingVoiceId,
            String speakingPlaybackSpeed, int dailyListeningGoalCount, List<ListeningTaskType> defaultListeningTaskTypes,
            String pendingOriginLanguage, String pendingLearningLanguage, String pendingFeedbackLanguage,
            String pendingTimezone, Integer pendingDailySentenceCount, Integer pendingDailySpeakingGoalMinutes,
            Integer pendingDailyListeningGoalCount, LocalDate pendingEffectiveDate, int minDailySentenceCount,
            int maxDailySentenceCount, int minDailySpeakingGoalMinutes, int maxDailySpeakingGoalMinutes,
            int minDailyListeningGoalCount, int maxDailyListeningGoalCount, boolean configured) {
        this(originLanguage, learningLanguage, feedbackLanguage, timezone, dailySentenceCount, dailySpeakingGoalMinutes,
                speakingVoiceId, speakingPlaybackSpeed, dailyListeningGoalCount, defaultListeningTaskTypes,
                pendingOriginLanguage, pendingLearningLanguage, pendingFeedbackLanguage, pendingTimezone,
                pendingDailySentenceCount, pendingDailySpeakingGoalMinutes, pendingDailyListeningGoalCount,
                pendingEffectiveDate, minDailySentenceCount, maxDailySentenceCount, minDailySpeakingGoalMinutes,
                maxDailySpeakingGoalMinutes, minDailyListeningGoalCount, maxDailyListeningGoalCount, configured, null);
    }

    public UserSettingResponseDto {
        // 외부 응답과 snapshot에서 같은 목록을 읽더라도 호출자가 내부 상태를 변경하지 못한다.
        defaultListeningTaskTypes = defaultListeningTaskTypes == null ? null : List.copyOf(defaultListeningTaskTypes);
    }
}
