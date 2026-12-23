package jp.co.translacat.domain.voice.enums;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.global.exception.BusinessException;

/**
 * 音声入力の種類とは独立した、認識と翻訳の処理経路。
 */
public enum VoiceProcessingMode {
    FREE,
    LIVE,
    LIVE_ENHANCED,
    FINAL;

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 保存時の処理経路を返す。以前のセッションには処理経路がないため null を返す。
     */
    public static VoiceProcessingMode fromSnapshot(String snapshot) {
        if (snapshot == null || snapshot.isBlank()) {
            return null;
        }

        try {
            var root = JSON.readTree(snapshot);
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException("Voice policy must be an object.");
            }
            var mode = root.path("processingMode");
            return mode.isMissingNode() ? null : valueOf(mode.asText());
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            throw new BusinessException("Invalid Voice processing policy.", VoiceErrorCode.REQUEST_INVALID);
        }
    }

    /**
     * 現在の会員権限でこの処理経路を開始・再接続できるか返す。
     */
    public boolean allows(Role role) {
        return role == Role.ADMIN || (role == Role.USER && (this == FREE || this == LIVE));
    }
}
