package jp.co.translacat.infrastructure.languagelearning.gateway;

import jp.co.translacat.domain.languagelearning.setting.dto.request.UserSettingUpdateRequestDto;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningServiceException;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningSettingsClient;
import jp.co.translacat.support.SettingsSnapshotFixtures;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RemoteSettingsGatewayTest {
    @SuppressWarnings("unchecked")
    private final ObjectProvider<LanguageLearningSettingsClient> provider = mock(ObjectProvider.class);
    private final UserRepository users = mock(UserRepository.class);
    private final LanguageLearningSettingsClient client = mock(LanguageLearningSettingsClient.class);

    // 사용자가 존재하고 LL 클라이언트가 제공되는 설정 게이트웨이의 테스트 의존성을 반환한다.
    private RemoteSettingsAccess access() {
        when(provider.getIfAvailable()).thenReturn(client);
        when(users.existsById(123L)).thenReturn(true);
        return new RemoteSettingsAccess(provider, users);
    }

    // 설정 클라이언트가 없으면 사용자 확인과 대체 읽기 없이 서비스 비활성 오류로 끝나는지 확인한다.
    @Test
    void disabledClientFailsClosedWithoutCoreSettingsFallback() {
        // 준비
        var access = new RemoteSettingsAccess(provider, users);

        // 실행
        var error = assertThrows(LanguageLearningServiceException.class, () -> access.forUser(123L));

        // 검증
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
        verifyNoInteractions(users, client);
    }

    // Core에 없는 사용자 설정을 읽을 때 LL 호출이나 학습자 생성으로 이어지지 않는지 확인한다.
    @Test
    void missingCoreUserNeverCreatesRemoteLearner() {
        // 준비
        var gateway = new RemoteUserSettingsGateway(access());

        // 실행
        assertThrows(BusinessException.class, () -> gateway.get(999L));

        // 검증
        verifyNoInteractions(client);
    }

    // 사용자 설정의 원격 응답 객체가 그대로 전달되고 다른 읽기는 실행되지 않는지 확인한다.
    @Test
    void userReadReturnsTheRemotePublicContract() {
        // 준비
        var gateway = new RemoteUserSettingsGateway(access());
        var response = SettingsSnapshotFixtures.userDto();
        when(client.getUserSettings(123L)).thenReturn(response);

        // 실행
        var actual = gateway.get(123L);

        // 검증
        assertSame(response, actual);
        verify(client).getUserSettings(123L);
        verifyNoMoreInteractions(client);
    }

    // LL 설정 조회 예외를 그대로 전달하고 조회를 다시 시도하지 않는지 확인한다.
    @Test
    void remoteErrorDoesNotTryAnotherReadSource() {
        // 준비
        var gateway = new RemoteUserSettingsGateway(access());
        var failure = new LanguageLearningServiceException(HttpStatus.BAD_GATEWAY, "LL_SERVICE_UNAVAILABLE", "실패");
        when(client.getUserSettings(123L)).thenThrow(failure);

        // 실행
        var actual = assertThrows(LanguageLearningServiceException.class, () -> gateway.get(123L));

        // 검증
        assertSame(failure, actual);
        verify(client, times(1)).getUserSettings(123L);
        verifyNoMoreInteractions(client);
    }

    // 실제 요청 사용자와 원래 설정 변경 객체를 전달하고 대응하는 LL 응답을 보존하는지 확인한다.
    @Test
    void userUpdateUsesActualUserAndPreservesResponse() {
        // 준비
        var gateway = new RemoteUserSettingsGateway(access());

        // 계정과 변경 값이 정확히 같은 경우에만 대역이 응답하도록 구성한다.
        var request = new UserSettingUpdateRequestDto(null, null, null, 7, null, null, null, null, null);
        var response = SettingsSnapshotFixtures.userDto();
        when(client.updateUserSettings(123L, request)).thenReturn(response);

        // 실행
        var actual = gateway.update(123L, request);

        // 검증
        assertSame(response, actual);
    }

    // 관리자용 설정 조회는 Core에 존재하는 인증 계정으로 호출하고 받은 외부 DTO를 그대로 반환해야 한다.
    @Test
    void publicAdminReadUsesTheAuthenticatedCoreIdentity() {
        // 준비
        var gateway = new RemoteAdminSettingsGateway(access());
        var response = SettingsSnapshotFixtures.adminDto();
        when(client.getAdminSettings(123L)).thenReturn(response);

        // 실행
        var actual = gateway.getSettings(123L);

        // 검증
        assertSame(response, actual);
        verify(client).getAdminSettings(123L);
        // 관리자 경로에서도 인증 계정이 Core에 있는지 검사했음을 함께 확인한다.
        verify(users).existsById(123L);
    }
}
