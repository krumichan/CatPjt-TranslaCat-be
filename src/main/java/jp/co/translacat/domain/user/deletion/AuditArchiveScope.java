package jp.co.translacat.domain.user.deletion;

import java.util.Arrays;
import java.util.Optional;
import java.util.Set;

/** 고정 이관 목록과 Core 단계, 원격 세대를 한 도메인으로 묶는다. */
enum AuditArchiveScope {
    CHAT("chataudit", "SRC:ARCHIVE_CHATAUDIT", Set.of(
            "chat_ai_agent", "chat_ai_system_setting", "chat_message", "chat_message_translation",
            "chat_notification", "chat_room", "chat_room_ai_activity", "chat_room_ai_member",
            "chat_room_ai_setting", "chat_room_member", "open_chat_ban", "open_chat_member_profile",
            "open_chat_room", "user_chat_language_setting")),
    LL("llaudit", "SRC:ARCHIVE_LLAUDIT", Set.of(
            "language_learning_activity", "language_learning_admin_setting",
            "language_learning_admin_setting_audit", "language_learning_custom_keyword",
            "language_learning_daily_item", "language_learning_daily_set",
            "language_learning_generation_fingerprint", "language_learning_keyword_mastery",
            "language_learning_level_test_evaluation", "language_learning_level_test_item",
            "language_learning_level_test_question_candidate", "language_learning_level_test_question_pool",
            "language_learning_level_test_response", "language_learning_level_test_session",
            "language_learning_listening_daily_set", "language_learning_listening_evaluation_report",
            "language_learning_listening_item", "language_learning_listening_item_attempt",
            "language_learning_listening_metric_history", "language_learning_listening_outbox",
            "language_learning_listening_playback_event", "language_learning_listening_policy_setting",
            "language_learning_listening_session", "language_learning_listening_task_evaluation",
            "language_learning_listening_task_response", "language_learning_metric_history",
            "language_learning_practice_attempt", "language_learning_practice_metric_score",
            "language_learning_practice_question", "language_learning_practice_set", "language_learning_profile",
            "language_learning_profile_evidence", "language_learning_profile_signal",
            "language_learning_recommendation", "language_learning_speaking_ai_usage",
            "language_learning_speaking_coaching_result", "language_learning_speaking_evaluation",
            "language_learning_speaking_evaluation_job", "language_learning_speaking_evaluation_metric",
            "language_learning_speaking_read_aloud_problem_evaluation", "language_learning_speaking_session",
            "language_learning_speaking_topic", "language_learning_speaking_turn",
            "language_learning_stt_error_report", "language_learning_system_keyword",
            "language_learning_system_keyword_locale", "language_learning_user_setting",
            "language_learning_user_system_keyword", "language_learning_vocabulary_mastery",
            "language_learning_writing_answer", "language_learning_writing_evaluation"));

    final String domain;
    final String step;
    final String generation;
    final Set<String> tables;

    AuditArchiveScope(String domain, String step, Set<String> tables) {
        this.domain = domain;
        this.step = step;
        this.generation = domain + "-20261227-v1";
        this.tables = tables;
    }

    /** 익숙한 단계 이름만 허용해 영수증이나 라우팅을 다른 업무에 재사용하지 못하게 한다. */
    static Optional<AuditArchiveScope> forStep(String step) {
        return Arrays.stream(values()).filter(scope -> scope.step.equals(step)).findFirst();
    }
}
