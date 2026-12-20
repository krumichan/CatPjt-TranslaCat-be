package jp.co.translacat.domain.voice.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.voice.enums.VoiceSourceLanguageMode;
import jp.co.translacat.global.exception.BusinessException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 자동 감지 회의의 언어 순서를 검증하고 채널의 이전 언어와 독립적으로 발화별 번역 방향을 정한다. */
public final class VoiceMeetingLanguages {
    private static final int MAX_LANGUAGES = 6;
    private static final ObjectMapper JSON = new ObjectMapper();

    private VoiceMeetingLanguages() {}

    /**
     * 자동 감지의 회의 언어를 소문자로 정규화하고 입력 순서를 보존한다.
     *
     * @param languages 선택한 언어. null만 기존 단방향 설정으로 취급한다.
     * @param mode 원문 언어 선택 방식
     * @param target 세션의 정규화된 기본 번역 언어
     * @return 변경 불가능한 목록. 단방향이면 빈 목록
     * @throws BusinessException 개수, 지원 언어, 중복 또는 첫 번째 언어 조건이 맞지 않는 경우
     */
    public static List<String> validate(List<String> languages, VoiceSourceLanguageMode mode, String target) {
        if (languages == null) {
            return List.of();
        }
        if (mode != VoiceSourceLanguageMode.AUTO || languages.size() < 2 || languages.size() > MAX_LANGUAGES) {
            throw invalidSelection();
        }

        // 대소문자만 다른 항목도 같은 언어다. 첫 번째와 두 번째 항목으로 번역 방향이 정해지므로 정렬하지 않는다.
        List<String> ordered = new ArrayList<>(languages.size());
        for (String language : languages) {
            String code = language == null ? "" : language.toLowerCase(Locale.ROOT);
            if (!VoicePolicy.SUPPORTED_LANGUAGES.contains(code)) {
                throw new BusinessException("Unsupported Voice meeting language.", VoiceErrorCode.LANGUAGE_UNSUPPORTED);
            }
            if (ordered.contains(code)) {
                throw invalidSelection();
            }
            ordered.add(code);
        }

        if (!ordered.getFirst().equals(target)) {
            throw invalidSelection();
        }
        return List.copyOf(ordered);
    }

    /**
     * 이전 정책에는 회의 언어가 없어도 된다. 잘못된 목록을 단방향으로 간주하면 번역 방향이 바뀌므로 거절한다.
     *
     * @param snapshot 생성 시 저장된 세션 정책 JSON
     * @param mode 세션의 원문 언어 선택 방식
     * @param target 기본 번역 언어
     * @return 검증한 회의 언어 순서 또는 단방향 세션의 빈 목록
     * @throws BusinessException 정책이나 회의 언어 목록을 읽을 수 없는 경우
     */
    public static List<String> fromSnapshot(String snapshot, VoiceSourceLanguageMode mode, String target) {
        if (snapshot == null || snapshot.isBlank()) {
            return List.of();
        }

        // 요청과 같은 규칙으로 저장값을 해석해 재연결과 이력에서도 동일한 방향을 적용한다.
        try {
            var languages = JSON.readTree(snapshot).path("meetingLanguages");
            if (languages.isMissingNode()) {
                return List.of();
            }
            if (!languages.isArray() || languages.size() > MAX_LANGUAGES) {
                throw invalidSelection();
            }
            List<String> codes = new ArrayList<>(languages.size());
            languages.forEach(code -> codes.add(code.textValue()));
            return validate(codes, mode, target);
        } catch (JsonProcessingException exception) {
            throw invalidSelection();
        }
    }

    /**
     * 발화가 기본 번역 언어인 경우에만 두 번째 언어로 번역한다.
     *
     * @param languages 검증된 우선순위 목록. 단방향이면 빈 목록
     * @param target 기본 번역 언어
     * @param detected 현재 발화의 감지 언어. 판정할 수 없으면 null
     * @return 해당 발화의 번역 언어
     */
    public static String targetFor(List<String> languages, String target, String detected) {
        return !languages.isEmpty() && target.equals(detected) ? languages.get(1) : target;
    }

    // 언어 선택 오류는 기존 원문 언어 입력 오류로 전달한다.
    private static BusinessException invalidSelection() {
        return new BusinessException("Invalid Voice meeting language selection.", VoiceErrorCode.SOURCE_LANGUAGE_INVALID);
    }
}
