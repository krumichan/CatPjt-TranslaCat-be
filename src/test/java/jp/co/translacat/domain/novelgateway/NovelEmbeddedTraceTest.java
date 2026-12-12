package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayTrace;
import jp.co.translacat.novel.application.CatalogFacade;
import jp.co.translacat.novel.application.NovelFacade;
import jp.co.translacat.novel.application.RequestTrace;
import jp.co.translacat.novel.domain.NovelProblem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class NovelEmbeddedTraceTest {
    private final CatalogFacade catalog = mock(CatalogFacade.class);
    private final NovelEmbeddedService service =
            new NovelEmbeddedService(mock(NovelFacade.class), catalog, new ObjectMapper());
    private static final String TRACE = "9285ab95-7ce4-44dc-aa4e-d79682267251";

    @AfterEach
    void clearContext() {
        RequestContextHolder.resetRequestAttributes();
        RequestTrace.clear();
    }

    // 내장 호출이 HTTP 상관 ID를 볼 수 있고 호출이 끝난 뒤에는 추적 상태가 요청 스레드에서 제거되어야 한다.
    @Test
    void embeddedCommandKeepsHttpTraceAndClearsThreadLocalAfterReturn() {
        // 준비: HTTP 요청과 내장 모듈이 같은 추적 ID를 사용해야 한다.
        bind(TRACE);
        when(catalog.snapshot(73, "catalog-id")).thenAnswer(invocation -> {
            // 내부 위임이 실행되는 바로 그 시점에 요청의 추적 상태를 관측한다.
            assertThat(RequestTrace.current()).isNotNull();
            assertThat(RequestTrace.idOrNew()).isEqualTo(TRACE);
            return null;
        });

        // 실행
        service.catalogStatus(73, "syosetu", "catalog-id");

        // 검증: 재사용되는 요청 스레드에 이전 작업의 추적값을 남기지 않는다.
        verify(catalog).snapshot(73, "catalog-id");
        assertThat(RequestTrace.current()).isNull();
    }

    // 형식이 잘못됐거나 중복된 추적 헤더는 내장 서비스 호출 전에 입력 오류로 처리한다.
    @ParameterizedTest
    @ValueSource(strings = {"malformed", "duplicate"})
    void invalidTraceNeverReachesEmbeddedCommand(String kind) {
        // 동일한 요청 스코프에 케이스별 추적 헤더를 설정하고 내장 서비스에는 합성 입력을 보내지 않는다.
        var request = bind(kind.equals("malformed") ? "not-a-uuid" : TRACE);
        if (kind.equals("duplicate"))
            request.addHeader(NovelGatewayTrace.HEADER, TRACE);

        // 실행 / 검증
        assertThatThrownBy(() -> service.catalogStatus(73, "syosetu", "catalog-id"))
                .isInstanceOf(NovelGatewayException.class)
                .hasMessageContaining("NOVEL_TRACE_INVALID");
        verifyNoInteractions(catalog);
        assertThat(RequestTrace.current()).isNull();
    }

    // 내장 서비스가 업무 오류를 반환해도 공개 오류 코드를 보존하고 스레드의 추적 상태를 정리해야 한다.
    @Test
    void domainFailureAlsoClearsRequestScope() {
        // 준비: 실패한 내장 호출도 예외 계약과 추적 수명 정리를 함께 보존한다.
        bind(TRACE);
        when(catalog.snapshot(73, "catalog-id")).thenAnswer(invocation -> {
            assertThat(RequestTrace.idOrNew()).isEqualTo(TRACE);
            // 내부 추적 ID가 설치된 것을 검증한 뒤 업무 예외를 발생시켜 정리 경로를 확인한다.
            throw new NovelProblem("CATALOG_NOT_FOUND", 404);
        });

        // 실행 / 검증
        assertThatThrownBy(() -> service.catalogStatus(73, "syosetu", "catalog-id"))
                .isInstanceOf(NovelGatewayException.class)
                .hasMessageContaining("CATALOG_NOT_FOUND");
        assertThat(RequestTrace.current()).isNull();
    }

    // 합성 추적 헤더를 가진 Servlet 요청을 현재 테스트 스레드에 등록해 반환한다. 종료 시 테스트가 이를 정리한다.
    private MockHttpServletRequest bind(String id) {
        var request = new MockHttpServletRequest();
        request.addHeader(NovelGatewayTrace.HEADER, id);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        return request;
    }
}
