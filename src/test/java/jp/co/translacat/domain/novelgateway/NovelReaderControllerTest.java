package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class NovelReaderControllerTest {
    // 후속 후보는 한 회차의 원문 첫 시도에서만 받으며 문자열 ID 외의 데이터는 전달하지 않는다.
    @Test
    void invalidAudioBatchHintsNeverReachFacade() throws Exception {
        // 준비: 모든 요청은 정상적인 단일 문장 정보에서 한 조건씩 바꾼다.
        var facade = mock(NovelReaderFacade.class);
        var mvc = MockMvcBuilders.standaloneSetup(new NovelReaderController(facade))
                .setControllerAdvice(new NovelReaderExceptionAdvice())
                .build();
        var json = new ObjectMapper();
        var valid = json.readTree("""
                {"revision":"r1","segmentId":"s2","language":"ja","voice":"qwen-prepared-01",
                 "partIndex":0,"retryAttempt":0,"afterSegmentId":"s1","batchNextSegmentIds":["s3"]}
                """);

        // 실행: 중복, 본문 주입, 형식·개수 위반, 다른 언어·보이스·재시도·뒷조각을 HTTP에서 거부한다.
        for (String fields : java.util.List.of(
                "\"batchNextSegmentIds\":[]", "\"batchNextSegmentIds\":[\"s3\",\"s3\"]",
                "\"batchNextSegmentIds\":[\"s1\"]", "\"batchNextSegmentIds\":[\"s2\"]",
                "\"batchNextSegmentIds\":[\"本文。\"]", "\"batchNextSegmentIds\":[null]",
                "\"batchNextSegmentIds\":[123]", "\"batchNextSegmentIds\":[true]",
                "\"batchNextSegmentIds\":[\"" + "s".repeat(129) + "\"]",
                "\"batchNextSegmentIds\":[\"a\",\"b\",\"c\",\"d\",\"e\",\"f\",\"g\",\"h\"]",
                "\"language\":\"ko\"", "\"voice\":\"marin\",\"afterSegmentId\":null",
                "\"partIndex\":1,\"afterSegmentId\":null", "\"partIndex\":null",
                "\"retryAttempt\":1", "\"retryAttempt\":null")) {
            var body = (com.fasterxml.jackson.databind.node.ObjectNode) valid.deepCopy();
            body.setAll((com.fasterxml.jackson.databind.node.ObjectNode) json.readTree("{" + fields + "}"));
            mvc.perform(post("/api/v1/syosetu/n123aa/episodes/1/audio")
                            .contentType("application/json").content(body.toString()))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.body.code").value("NOVEL_REQUEST_INVALID"));
        }

        // 검증: 어떤 잘못된 입력도 합성이나 캐시 조회까지 진행하지 않는다.
        verifyNoInteractions(facade);
    }

    // HTTP에서 명시한 영어 목표를 유지하고, 목표 언어를 생략한 이전 번역 요청은 한국어로 전달해야 한다.
    @Test
    void englishReaderAndCommandsKeepAnExplicitTargetWhileOldBodiesDefaultToKorean() throws Exception {
        // 준비: 영어와 기존 한국어 호출이 서로 다른 계약으로 전달되는지 HTTP에서 확인한다.
        var facade = mock(NovelReaderFacade.class);
        var json = new ObjectMapper();
        var address = new NovelReaderAddress("syosyetu", "n123aa", "1");
        when(facade.reader(address, "en")).thenReturn(json.readTree("{\"targetLanguage\":\"en\",\"segments\":[]}"));
        var mvc = MockMvcBuilders.standaloneSetup(new NovelReaderController(facade))
                          .setControllerAdvice(new NovelReaderExceptionAdvice())
                          .build();

        // 실행
        mvc.perform(get("/api/v1/syosyetu/n123aa/episodes/1/reader").param("targetLanguage", "en"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.body.targetLanguage").value("en"));
        mvc.perform(post("/api/v1/syosyetu/n123aa/episodes/1/translations")
                            .contentType("application/json")
                            .content("{\"revision\":\"r1\",\"idempotencyKey\":\"english\",\"targetLanguage\":\"en\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/syosyetu/n123aa/episodes/1/translations")
                            .contentType("application/json")
                            .content("{\"revision\":\"r1\",\"idempotencyKey\":\"legacy\"}"))
                .andExpect(status().isOk());

        // 동일한 경로의 두 요청이 서로 다른 대상 언어로 facade에 전달됐는지 비교한다.
        verify(facade).start(address, new NovelReaderCommandService.TranslationStart("r1", "english", false, "en"));
        verify(facade).start(address, new NovelReaderCommandService.TranslationStart("r1", "legacy", false, "ko"));
    }

    // 영어 번역 문맥과 다른 낭독 언어 또는 지원하지 않는 목표 언어는 400으로 마무리해야 한다.
    @Test
    void englishAudioCannotSelectKoreanTextAndInvalidTargetsNeverReachFacade() throws Exception {
        // 준비
        var facade = mock(NovelReaderFacade.class);
        var mvc = MockMvcBuilders.standaloneSetup(new NovelReaderController(facade))
                          .setControllerAdvice(new NovelReaderExceptionAdvice())
                          .build();

        // 실행: 영어 context의 한국어 낭독과 지원하지 않는 번역 목표 언어는 모두 거부한다.
        mvc.perform(
                   post("/api/v1/syosyetu/n123aa/episodes/1/audio")
                           .contentType("application/json")
                           .content(
                                   "{\"revision\":\"r1\",\"segmentId\":\"s1\",\"language\":\"ko\",\"targetLanguage\":\"en\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/syosyetu/n123aa/episodes/1/translations")
                            .contentType("application/json")
                            .content("{\"revision\":\"r1\",\"idempotencyKey\":\"bad\",\"targetLanguage\":\"ja\"}"))
                .andExpect(status().isBadRequest());

        // 두 HTTP 오류가 실제 낭독과 번역 작업 호출 전에 처리됐는지 확인한다.
        verifyNoInteractions(facade);
    }
    // 번역 취소 응답은 공통 응답 구조와 캐시 금지 헤더를 제공하고 올바른 회차 작업 ID를 전달해야 한다.
    @Test
    void cancellationUsesTheSamePublicEnvelopeAndNoStorePolicy() throws Exception {
        // 준비: 취소는 번역 결과를 삭제하지 않는 별도 명령이다.
        var facade = mock(NovelReaderFacade.class);
        var mvc = MockMvcBuilders.standaloneSetup(new NovelReaderController(facade))
                          .setControllerAdvice(new NovelReaderExceptionAdvice())
                          .build();

        // 실행 및 검증
        mvc.perform(post("/api/v1/syosyetu/n123aa/episodes/1/translations/job_1/cancel"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.resultCode").value(200));

        // HTTP 응답을 확인한 뒤 주소와 작업 ID가 취소 호출에 보존됐는지 비교한다.
        verify(facade).cancel(new NovelReaderAddress("syosyetu", "n123aa", "1"), "job_1");
    }

    // 회차 읽기의 공개 응답이 기존 상태·본문 구조와 캐시 금지 헤더를 보존하는지 확인한다.
    @Test
    void preservesPublicEnvelopeAndDisablesSharedCaching() throws Exception {
        // 준비
        var facade = mock(NovelReaderFacade.class);
        when(facade.reader(any()))
                .thenReturn(new ObjectMapper().readTree("{\"revision\":\"r1\",\"state\":\"SOURCE_READY\"}"));
        var mvc = MockMvcBuilders.standaloneSetup(new NovelReaderController(facade))
                          .setControllerAdvice(new NovelReaderExceptionAdvice())
                          .build();

        // 합성 회차가 현재 HTTP 표현으로 감싸지고 revision이 본문 아래에 남는지 확인한다.
        mvc.perform(get("/api/v1/syosyetu/n123aa/episodes/1/reader"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body.revision").value("r1"));
    }

    // 지원하지 않는 음성 언어는 공개 입력 오류로 보여 주고 낭독 호출을 실행하지 않아야 한다.
    @Test
    void malformedPaidCommandDoesNotCallFacade() throws Exception {
        // 준비
        var facade = mock(NovelReaderFacade.class);
        var mvc = MockMvcBuilders.standaloneSetup(new NovelReaderController(facade))
                          .setControllerAdvice(new NovelReaderExceptionAdvice())
                          .build();

        // 지원 범위 밖의 음성 언어를 보내고 공개 오류와 낭독 서비스 미호출을 확인한다.
        mvc.perform(post("/api/v1/syosyetu/n123aa/episodes/1/audio")
                            .contentType("application/json")
                            .content("{\"revision\":\"r1\",\"segmentId\":\"s1\",\"language\":\"gemini\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.body.code").value("NOVEL_REQUEST_INVALID"));
        verifyNoInteractions(facade);
    }

    // 원문 서비스의 일시 오류를 성공 응답으로 바꾸지 않고 기존 503 및 공개 오류 코드로 표현한다.
    @Test
    void backendFailureRemainsExplicitWithoutLegacyGenerationFallback() throws Exception {
        // 준비
        var facade = mock(NovelReaderFacade.class);
        when(facade.reader(any())).thenThrow(new NovelGatewayException(503, "NOVEL_SOURCE_UNAVAILABLE", true));
        var mvc = MockMvcBuilders.standaloneSetup(new NovelReaderController(facade))
                          .setControllerAdvice(new NovelReaderExceptionAdvice())
                          .build();

        // 외부 원문 오류를 설정한 뒤 실제 읽기 경로의 HTTP 상태와 공개 코드가 일치하는지 확인한다.
        mvc.perform(get("/api/v1/syosyetu/n123aa/episodes/1/reader"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.resultCode").value(503))
                .andExpect(jsonPath("$.body.code").value("NOVEL_SOURCE_UNAVAILABLE"));
    }
}
