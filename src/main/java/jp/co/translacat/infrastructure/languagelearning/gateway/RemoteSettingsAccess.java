package jp.co.translacat.infrastructure.languagelearning.gateway;

import jp.co.translacat.domain.languagelearning.support.LanguageLearningErrorCode;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningServiceException;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningSettingsClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 외부 요청의 로그인/역할 검사는 기존 Security와 Controller에서 수행한다.
 */
@Component
public class RemoteSettingsAccess {
    private final ObjectProvider<LanguageLearningSettingsClient> clients;
    private final UserRepository users;

    public RemoteSettingsAccess(ObjectProvider<LanguageLearningSettingsClient> clients, UserRepository users) {
        this.clients = clients;
        this.users = users;
    }

    /**
     * LL 설정 클라이언트를 반환한다. 원격 연결이 설정되지 않았으면 503 예외를 던진다.
     */
    public LanguageLearningSettingsClient client() {
        LanguageLearningSettingsClient client = clients.getIfAvailable();

        // 클라이언트가 제공되지 않으면 설정 조회나 변경이 시작되기 전에 종료한다.
        if (client == null)
            throw new LanguageLearningServiceException(HttpStatus.SERVICE_UNAVAILABLE, "LL_SETTINGS_REMOTE_DISABLED",
                    "언어학습 Settings 연결이 활성화되지 않았습니다.");
        return client;
    }

    /**
     * 원격 설정 연결이 활성화돼 있고 Core에 사용자가 존재할 때 호출에 사용할 클라이언트를 반환한다.
     * 연결 오류와 사용자 없음은 각각 대응하는 서비스 오류로 전달한다.
     */
    public LanguageLearningSettingsClient forUser(Long userId) {
        LanguageLearningSettingsClient client = client();

        // 연결 확인을 먼저 처리한 뒤 사용자 존재를 확인해 장애와 잘못된 사용자 입력을 구분한다.
        if (userId == null || userId <= 0 || !users.existsById(userId)) {
            throw new BusinessException("사용자를 찾을 수 없습니다.", LanguageLearningErrorCode.USER_NOT_FOUND);
        }
        return client;
    }
}
