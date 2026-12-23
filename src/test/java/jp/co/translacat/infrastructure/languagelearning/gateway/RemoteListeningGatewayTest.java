package jp.co.translacat.infrastructure.languagelearning.gateway;

import jp.co.translacat.domain.languagelearning.listening.port.ListeningGateway;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningListeningClient;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningServiceException;
import jp.co.translacat.infrastructure.languagelearning.client.config.ListeningClientConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RemoteListeningGatewayTest {
    // 이전에 쓰던 비활성 값이 있어도 듣기에 필요한 실제 전송 빈이 없으면 시작이 실패해야 한다.
    @Test
    void missingRequiredClientFailsStartupEvenWithRetiredFalseSetting() {
        // 준비: 없어진 OFF 값을 전달해도 실제 원격 client 구성을 생략할 수 없다.
        var runner = new ApplicationContextRunner()
                             .withPropertyValues("language-learning.remote.enabled=false")
                             .withUserConfiguration(ListeningClientConfiguration.class, RemoteListeningGateway.class);

        // 실행 / 검증: 필수 전송 빈 누락은 비활성 503 상태로 기동하지 않고 시작 시 실패한다.
        runner.run(context -> {
            // 실패 원인에 필요한 클라이언트 빈과 RestClient 타입이 있는지 확인해 의도한 조립 문제가 맞는지 검사한다.
            assertNotNull(context.getStartupFailure());
            assertTrue(context.getStartupFailure().getMessage().contains("languageLearningListeningClient"));
            assertTrue(context.getStartupFailure().getMessage().contains("RestClient"));
        });
    }

    // 실제 Spring 컨텍스트에서 선택한 듣기 게이트웨이가 성공 객체와 오디오 오류를 그대로 반환하고 추가 호출하지 않는지 확인한다.
    @Test
    void enabledGatewayPreservesRemoteResultAndFailureWithoutRetry() {
        // 준비: 실제 전송 클래스와 Gateway가 함께 있을 때의 우선 빈 및 응답 전달을 확인한다.
        var client = mock(LanguageLearningListeningClient.class);
        var response = new Object();
        var body = Map.of("synthetic", true);
        when(client.post(123L, "/sessions", body, Object.class)).thenReturn(response);
        var failure = new LanguageLearningServiceException(
                HttpStatus.NOT_FOUND, "LISTENING_AUDIO_NOT_FOUND", "합성 오디오 없음");
        when(client.audio(123L, "/audio/synthetic")).thenThrow(failure);
        var runner = new ApplicationContextRunner()
                             .withUserConfiguration(RemoteListeningGateway.class)
                             .withBean(LanguageLearningListeningClient.class, () -> client);

        // 실행: 업무 요청과 오디오 요청 모두 기존 전송 클라이언트로 전달한다.
        runner.run(context -> {
            var gateway = context.getBean(ListeningGateway.class);
            var actual = gateway.post(123L, "/sessions", body, Object.class);
            var error =
                    assertThrows(LanguageLearningServiceException.class, () -> gateway.audio(123L, "/audio/synthetic"));

            // 검증: 원본 결과·오류가 유지되며 추가 호출이나 숨은 재시도가 없다.
            assertInstanceOf(RemoteListeningGateway.class, gateway);
            assertSame(response, actual);
            assertSame(failure, error);
            verify(client, times(1)).post(123L, "/sessions", body, Object.class);
            verify(client, times(1)).audio(123L, "/audio/synthetic");

            // 원래 요청 횟수를 검증한 다음 대역의 추가 호출이 없는지도 검사한다.
            verifyNoMoreInteractions(client);
        });
    }
}
