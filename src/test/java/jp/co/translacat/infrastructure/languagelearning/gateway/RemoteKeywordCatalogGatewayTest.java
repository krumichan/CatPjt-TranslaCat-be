package jp.co.translacat.infrastructure.languagelearning.gateway;

import jp.co.translacat.domain.languagelearning.common.enums.KeywordType;
import jp.co.translacat.domain.languagelearning.keyword.dto.request.KeywordCreateRequestDto;
import jp.co.translacat.domain.languagelearning.keyword.dto.response.KeywordListResponseDto;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningKeywordClient;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningServiceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RemoteKeywordCatalogGatewayTest {
    @SuppressWarnings("unchecked")
    private final ObjectProvider<LanguageLearningKeywordClient> clients = mock(ObjectProvider.class);
    private final LanguageLearningKeywordClient client = mock(LanguageLearningKeywordClient.class);
    private final UserRepository users = mock(UserRepository.class);
    private final RemoteKeywordCatalogGateway gateway = new RemoteKeywordCatalogGateway(clients, users);

    // 각 사례가 아이디 검증을 독립 실행할 수 있도록 활성 원격 클라이언트와 존재하는 두 계정을 준비한다.
    @BeforeEach
    void setup() {
        when(clients.getIfAvailable()).thenReturn(client);
        when(users.existsById(123L)).thenReturn(true);
        when(users.existsById(900L)).thenReturn(true);
    }

    // 연결을 사용할 수 없으면 서비스 비활성 오류를 반환하고 Core 사용자 조회나 키워드 호출을 시작하지 않아야 한다.
    @Test
    void disabledRemoteNeverFallsBackToCoreCatalog() {
        when(clients.getIfAvailable()).thenReturn(null);

        // 클라이언트가 없는 상태에서 사용자 검증과 원격 처리 모두 시작되지 않음을 확인한다.
        var error = assertThrows(LanguageLearningServiceException.class, () -> gateway.getKeywords(123L, "ko"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
        assertEquals("LL_KEYWORDS_REMOTE_DISABLED", error.getErrorCode());
        verifyNoInteractions(client, users);
    }

    // Core에 없는 사용자로 커스텀 키워드를 추가하면 원격 쓰기에 도달하지 않아야 한다.
    @Test
    void unknownUserDoesNotGetAnInternalTokenOrRemoteWrite() {
        var change = new KeywordCreateRequestDto("IT", KeywordType.TOPIC, null, null, null);
        assertThrows(BusinessException.class, () -> gateway.createCustom(999L, change));
        verifyNoInteractions(client);
    }

    // 확인된 계정과 원래 로케일로 키워드 목록을 요청하고 받은 목록을 보존하는지 확인한다.
    @Test
    void verifiedIdentityAndLocaleArePassedWithoutCoreLearningQueries() {
        // 준비
        var response = new KeywordListResponseDto(List.of(), List.of());
        when(client.list(123L, "learning")).thenReturn(response);

        // 실행·검증
        assertSame(response, gateway.getKeywords(123L, "learning"));
        verify(client).list(123L, "learning");
    }

    // 키워드 생성과 시스템 키워드 선택은 호출자가 준 계정과 요청 값만 LL에 전달해야 한다.
    @Test
    void creationAndSelectionForwardOnlyExternalArguments() {
        // 준비
        var change = new KeywordCreateRequestDto("IT", KeywordType.TOPIC, null, null, null);

        // 실행
        gateway.createCustom(123L, change);
        gateway.selectSystem(123L, 10L, true);

        // 검증
        verify(client).createCustom(123L, change);
        verify(client).selectSystem(123L, 10L, true);
    }

    // 관리자용 시스템 키워드 조회의 행위자가 실제 계정 ID인지 확인한다.
    @Test
    void administratorIdentityIsNotReplacedByAnArbitraryId() {
        when(client.listSystem(900L)).thenReturn(List.of());
        assertTrue(gateway.getSystemKeywords(900L).isEmpty());
        verify(client).listSystem(900L);
    }

    // 유효 후보 날짜를 그대로 전달하고 알려진 원격 오류를 같은 객체로 한 번만 반환하는지 확인한다.
    @Test
    void candidateDateAndRemoteFailureArePreservedWithoutRetry() {
        var date = LocalDate.of(2026, 9, 24);
        var error = new LanguageLearningServiceException(HttpStatus.BAD_GATEWAY, "TEST_DOWN", "테스트 장애");
        when(client.candidates(123L, date)).thenThrow(error);

        // 날짜가 같은 요청에서 정의한 오류를 받았는지 확인하고 재시도 횟수를 검사한다.
        assertSame(error, assertThrows(LanguageLearningServiceException.class, () -> gateway.candidates(123L, date)));
        verify(client, times(1)).candidates(123L, date);
    }
}
