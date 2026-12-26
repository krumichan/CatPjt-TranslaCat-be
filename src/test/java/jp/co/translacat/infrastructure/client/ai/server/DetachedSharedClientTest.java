package jp.co.translacat.infrastructure.client.ai.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.global.exception.AiServerCommunicationException;
import jp.co.translacat.infrastructure.client.legacy.ExternalApiClient;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class DetachedSharedClientTest {
    // 비활성 설정에서는 이전 공급자 주소와 키가 남아도 본문이나 인증 정보를 전송하지 않는다.
    @Test
    void disconnectedClientMakesNoCalls() {
        var transport = mock(ExternalApiClient.class);
        var client = new AiServerClient(transport, new ObjectMapper());
        var settings = new MockEnvironment().withProperty("translacat.ai.enabled", "false")
                .withProperty("ai-server.url", "http://127.0.0.1:1").withProperty("ai-server.api-key", "unused");

        client.configureAi(settings);

        assertThatThrownBy(() -> client.callBatchTranslation(List.of("test"), "sample"))
                .isInstanceOf(AiServerCommunicationException.class);
        assertThatThrownBy(client::callReceiptRuntimeIdentity).isInstanceOf(AiServerCommunicationException.class);
        verifyNoInteractions(transport);
    }
}
