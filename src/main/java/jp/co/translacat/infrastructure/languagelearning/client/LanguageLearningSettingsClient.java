package jp.co.translacat.infrastructure.languagelearning.client;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jp.co.translacat.domain.languagelearning.listening.setting.model.ListeningPolicySnapshot;
import jp.co.translacat.domain.languagelearning.setting.dto.request.AdminSettingUpdateRequestDto;
import jp.co.translacat.domain.languagelearning.setting.dto.request.UserSettingUpdateRequestDto;
import jp.co.translacat.domain.languagelearning.setting.dto.response.AdminSettingResponseDto;
import jp.co.translacat.domain.languagelearning.setting.dto.response.UserSettingResponseDto;
import jp.co.translacat.infrastructure.languagelearning.client.dto.InternalApiErrorDto;
import jp.co.translacat.infrastructure.languagelearning.client.security.LanguageLearningInternalJwtProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.io.IOException;

/**
 * Ktor가 Settings의 유일한 저장/정책 소유자다. 응용 수준 재시도·옛 DB fallback·dual-write는 없다.
 */
public class LanguageLearningSettingsClient {
    private static final String USER_SETTINGS_PATH = "/internal/v1/language-learning/settings";
    private static final String ADMIN_SETTINGS_PATH = "/internal/v1/admin/language-learning/settings";
    private static final String SERVICE_SETTINGS_PATH = "/internal/v1/service/language-learning/settings";
    private final RestClient restClient;
    private final LanguageLearningInternalJwtProvider jwtProvider;
    private final ObjectMapper objectMapper;

    public LanguageLearningSettingsClient(
            RestClient restClient, LanguageLearningInternalJwtProvider jwtProvider, ObjectMapper objectMapper) {
        this.restClient = restClient;
        this.jwtProvider = jwtProvider;
        // 다른 BE API의 JSON 정책을 변경하지 않는다. 누락된 primitive를 0/false로 받아들이지 않는다.
        this.objectMapper = objectMapper.copy()
                                    .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                                    .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                                    .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    public UserSettingResponseDto getUserSettings(Long userId) {
        return read(()
                            -> restClient.get()
                                    .uri(USER_SETTINGS_PATH)
                                    .header(HttpHeaders.AUTHORIZATION, bearer(jwtProvider.issueUserToken(userId)))
                                    .retrieve()
                                    .body(byte[].class),
                UserSettingResponseDto.class);
    }

    public UserSettingResponseDto updateUserSettings(Long userId, UserSettingUpdateRequestDto request) {
        return read(()
                            -> restClient.patch()
                                    .uri(USER_SETTINGS_PATH)
                                    .header(HttpHeaders.AUTHORIZATION, bearer(jwtProvider.issueUserToken(userId)))
                                    .body(request)
                                    .retrieve()
                                    .body(byte[].class),
                UserSettingResponseDto.class);
    }

    public AdminSettingResponseDto getAdminSettings(Long adminUserId) {
        return read(()
                            -> restClient.get()
                                    .uri(ADMIN_SETTINGS_PATH)
                                    .header(HttpHeaders.AUTHORIZATION, bearer(jwtProvider.issueAdminToken(adminUserId)))
                                    .retrieve()
                                    .body(byte[].class),
                AdminSettingResponseDto.class);
    }

    public AdminSettingResponseDto updateAdminSettings(Long adminUserId, AdminSettingUpdateRequestDto request) {
        return read(()
                            -> restClient.patch()
                                    .uri(ADMIN_SETTINGS_PATH)
                                    .header(HttpHeaders.AUTHORIZATION, bearer(jwtProvider.issueAdminToken(adminUserId)))
                                    .body(request)
                                    .retrieve()
                                    .body(byte[].class),
                AdminSettingResponseDto.class);
    }

    public ListeningPolicySnapshot getListeningPolicy() {
        return serviceGet("/listening-policy", ListeningPolicySnapshot.class);
    }

    private <T> T serviceGet(String path, Class<T> type) {
        return read(()
                            -> restClient.get()
                                    .uri(SERVICE_SETTINGS_PATH + path)
                                    .header(HttpHeaders.AUTHORIZATION, bearer(jwtProvider.issueSettingsServiceToken()))
                                    .retrieve()
                                    .body(byte[].class),
                type);
    }

    // 설정 요청을 한 번 실행해 검증된 DTO를 반환한다. HTTP 오류와 연결·변환 오류를 구분해 전달한다.
    private <T> T read(ClientCall call, Class<T> type) {
        try {
            // 받은 바이트가 비었거나 크기 한도를 넘었는지 파싱 전에 확인한다.
            byte[] bytes = call.execute();
            if (bytes == null || bytes.length == 0)
                throw failure("LL_EMPTY_RESPONSE", "Language Learning 서비스가 빈 응답을 반환했습니다.");
            if (bytes.length > 1_048_576)
                throw failure("LL_SETTINGS_CONTRACT_ERROR", "Language Learning 설정 응답이 너무 큽니다.");
            // 선택 필드의 버전 차이를 처리하고 필수 상태를 검사한 뒤에만 설정을 반환한다.
            T value = readResponse(bytes, type);
            if (value == null)
                throw failure("LL_EMPTY_RESPONSE", "Language Learning 서비스가 빈 응답을 반환했습니다.");
            validateResponse(value);
            return value;
        } catch (RestClientResponseException e) {
            throw responseException(e);
        } catch (ResourceAccessException e) {
            throw new LanguageLearningServiceException(HttpStatus.BAD_GATEWAY, "LL_SERVICE_UNAVAILABLE",
                    "Language Learning 서비스에 연결할 수 없습니다.", e);
        } catch (IOException | RestClientException | IllegalArgumentException e) {
            throw new LanguageLearningServiceException(HttpStatus.BAD_GATEWAY, "LL_SERVICE_RESPONSE_ERROR",
                    "Language Learning 서비스 응답을 처리할 수 없습니다.", e);
        }
    }

    private <T> T readResponse(byte[] bytes, Class<T> type) throws IOException {
        if (type != UserSettingResponseDto.class) {
            return objectMapper.readValue(bytes, type);
        }

        // LL 순차 배포 중 새 설명 언어 필드만 없으면 원문언어 기본값으로 보완한다.
        // 기존 필수 설정 필드는 동일한 엄격 역직렬화로 검사한다.
        var body = objectMapper.readTree(bytes);
        if (body instanceof ObjectNode settings) {
            if (!settings.has("feedbackLanguage")) {
                settings.set("feedbackLanguage", settings.get("originLanguage"));
            }
            if (!settings.has("pendingFeedbackLanguage")) {
                settings.putNull("pendingFeedbackLanguage");
            }
        }
        return objectMapper.treeToValue(body, type);
    }

    // 사용자 설정과 듣기 정책에서 소비자가 의존하는 필드의 존재와 설정 상태를 검사한다. 위반 시 계약 오류를 던진다.
    private static void validateResponse(Object value) {
        if (value instanceof UserSettingResponseDto dto) {
            // 현재 시간대·음성·재생 속도와 기본 듣기 유형을 확인한 뒤 언어쌍과 설정 완료 표시가 일치하는지 검사한다.
            if (dto.timezone() == null || dto.timezone().isBlank()
                    || dto.speakingVoiceId() == null || dto.speakingPlaybackSpeed() == null
                    || dto.defaultListeningTaskTypes() == null
                    || dto.configured() != (dto.originLanguage() != null && dto.learningLanguage() != null)) {
                throw failure("LL_SETTINGS_CONTRACT_ERROR", "사용자 설정 응답이 유효하지 않습니다.");
            }
        } else if (value instanceof ListeningPolicySnapshot dto
                && (dto.profilePolicyVersion() == null || dto.modelConfigVersion() == null)) {
            throw failure("LL_SETTINGS_CONTRACT_ERROR", "Listening 정책 버전이 없습니다.");
        }
    }

    // HTTP 실패의 상태와 사용 가능한 오류 코드를 LL 예외로 옮긴다. 형식이 맞지 않는 부분은 기본 문구를 사용한다.
    private LanguageLearningServiceException responseException(RestClientResponseException e) {
        InternalApiErrorDto error = readError(e.getResponseBodyAsByteArray());

        // 오류 본문을 먼저 해석한 뒤 코드와 문구를 따로 결정해 둘 중 유효한 값은 보존한다.
        String code = error == null || error.code() == null ? "LL_SERVICE_ERROR" : error.code();
        String message = error == null || error.message() == null ? "Language Learning 서비스 요청에 실패했습니다."
                                                                  : error.message();
        return new LanguageLearningServiceException(resolveStatus(e.getStatusCode()), code, message, e);
    }

    private InternalApiErrorDto readError(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > 65536)
            return null;
        try {
            return objectMapper.readValue(bytes, InternalApiErrorDto.class);
        } catch (IOException | IllegalArgumentException ignored) {
            return null;
        }
    }

    private HttpStatus resolveStatus(HttpStatusCode code) {
        HttpStatus status = HttpStatus.resolve(code.value());
        return status == null ? HttpStatus.BAD_GATEWAY : status;
    }

    private static LanguageLearningServiceException failure(String code, String message) {
        return new LanguageLearningServiceException(HttpStatus.BAD_GATEWAY, code, message);
    }

    private String bearer(String token) {
        return "Bearer " + token;
    }

    @FunctionalInterface
    private interface ClientCall {
        byte[] execute();
    }
}
