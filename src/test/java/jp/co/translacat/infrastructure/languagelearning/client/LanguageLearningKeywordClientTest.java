package jp.co.translacat.infrastructure.languagelearning.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Encoders;
import io.jsonwebtoken.security.Keys;
import jp.co.translacat.domain.languagelearning.common.enums.KeywordType;
import jp.co.translacat.domain.languagelearning.keyword.dto.request.KeywordCreateRequestDto;
import jp.co.translacat.domain.languagelearning.keyword.dto.request.KeywordUpdateRequestDto;
import jp.co.translacat.infrastructure.languagelearning.client.config.LanguageLearningClientProperties;
import jp.co.translacat.infrastructure.languagelearning.client.security.LanguageLearningInternalJwtProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class LanguageLearningKeywordClientTest {
    private static final String USER = "http://ll.test/internal/v1/language-learning/keywords";
    private static final String ADMIN = "http://ll.test/internal/v1/admin/language-learning/system-keywords";
    private static final Instant NOW = Instant.parse("2026-09-24T01:00:00Z");
    private static final byte[] KEY = new byte[32];
    private static final String ROW = """
            {"id":10,"text":"IT","displayName":"IT","secondaryDisplayName":null,
            "source":"SYSTEM","type":"TOPIC","canonicalKey":"it","parentKeywordId":null,
            "parentCanonicalKey":null,"sortOrder":0,"active":true,"selected":false,"pendingEffectiveDate":null}
            """;
    private MockRestServiceServer server;
    private LanguageLearningKeywordClient client;

    // 테스트마다 모의 교환을 준비하고 합성 키·고정 시계로 인증 계약을 재현한다.
    @BeforeEach
    void setup() {
        var properties = new LanguageLearningClientProperties();
        properties.getInternalJwt().setSecretBase64(Encoders.BASE64.encode(KEY));
        var jwt = new LanguageLearningInternalJwtProvider(properties, Clock.fixed(NOW, ZoneOffset.UTC));

        // 서명 설정 이후 테스트 전용 전송기를 바인딩해 요청이 외부로 나가지 않도록 한다.
        var builder = RestClient.builder().baseUrl("http://ll.test").defaultHeader("Content-Type", "application/json");
        server = MockRestServiceServer.bindTo(builder).build();
        client = new LanguageLearningKeywordClient(builder.build(), jwt, new ObjectMapper().findAndRegisterModules());
    }

    // Bearer 헤더를 검증해 테스트 계약의 발행자·수신자·서명과 일치하는 페이로드를 반환한다.
    private Claims claims(String authorization) {
        assertNotNull(authorization);
        assertTrue(authorization.startsWith("Bearer "));

        // 접두어를 검사한 뒤 고정 시각과 서명 키로 파싱해 단순 Base64 디코딩과 구분한다.
        return Jwts.parser()
                .clock(() -> Date.from(NOW))
                .verifyWith(Keys.hmacShaKeyFor(KEY))
                .requireIssuer("translacat-be")
                .requireAudience("translacat-ll")
                .build()
                .parseSignedClaims(authorization.substring(7))
                .getPayload();
    }

    // 키워드 조회에서 실제 사용자의 전용 토큰과 요청 로케일을 전달하고 과거 Core 학습 상태는 토큰에 싣지 않는지 확인한다.
    @Test
    void getUsesKeywordPurposeAndLocaleWithoutCoreLearningFact() {
        // 준비: 학습 사실을 실어 보내지 않는 전용 인증 계약을 확인한다.
        server.expect(requestTo(USER))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-TranslaCat-Locale", "learning"))
                .andExpect(request -> {
                    var value = claims(request.getHeaders().getFirst("Authorization"));
                    assertEquals("123", value.getSubject());
                    assertEquals("ll-keywords", value.get("tokenUse"));
                    assertNull(value.get("keywordLearningStarted"));
                })
                .andRespond(withSuccess(
                        "{\"systemKeywords\":[" + ROW + "],\"customKeywords\":[]}", MediaType.APPLICATION_JSON));
        // 실행·검증
        assertEquals(10L, client.list(123L, "learning").systemKeywords().get(0).id().longValue());
        server.verify();
    }

    // 커스텀 키워드 추가와 변경이 기존 JSON 필드명과 각각 POST·PATCH 메서드로 전송되는지 확인한다.
    @Test
    void customPostAndPatchKeepTheExternalRecordFieldNames() {
        server.expect(requestTo(USER + "/custom"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.text").value("IT"))
                .andExpect(jsonPath("$.type").value("TOPIC"))
                .andRespond(withSuccess(ROW, MediaType.APPLICATION_JSON));

        // 신규 추가 요청의 필드를 확인한 다음 변경은 대상 ID와 활성 필드만 보내는지 검사한다.
        server.expect(requestTo(USER + "/custom/10"))
                .andExpect(method(HttpMethod.PATCH))
                .andExpect(jsonPath("$.active").value(false))
                .andRespond(withSuccess(ROW, MediaType.APPLICATION_JSON));
        client.createCustom(123L, new KeywordCreateRequestDto("IT", KeywordType.TOPIC, null, null, null));
        client.updateCustom(123L, 10L, new KeywordUpdateRequestDto(null, null, null, false, null, null));
        server.verify();
    }

    // 시스템 키워드 선택은 PUT, 커스텀 삭제는 DELETE와 성공 확인 응답을 사용하는지 확인한다.
    @Test
    void selectionUsesPutAndDeleteChecksAcknowledgement() {
        server.expect(requestTo(USER + "/system/10/selection"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.selected").value(true))
                .andRespond(withSuccess(ROW, MediaType.APPLICATION_JSON));

        // 선택 변경의 DTO 응답과 별개로 삭제에는 성공 확인 값이 반환되도록 모의 요청을 설정한다.
        server.expect(requestTo(USER + "/custom/11"))
                .andExpect(method(HttpMethod.DELETE))
                .andRespond(withSuccess("true", MediaType.APPLICATION_JSON));
        client.selectSystem(123L, 10L, true);
        client.deleteCustom(123L, 11L);
        server.verify();
    }

    // 관리자 시스템 키워드 목록에 실제 행위자 ID와 ADMIN 역할을 보내고 JSON 배열을 목록으로 읽는지 확인한다.
    @Test
    void administratorUsesRealSubjectAndReturnsPlainList() {
        server.expect(requestTo(ADMIN))
                .andExpect(request -> {
                    var value = claims(request.getHeaders().getFirst("Authorization"));
                    assertEquals("900", value.getSubject());
                    assertEquals(List.of("ADMIN"), value.get("roles", List.class));
                })
                .andRespond(withSuccess("[" + ROW + "]", MediaType.APPLICATION_JSON));
        assertEquals(1, client.listSystem(900L).size());
        server.verify();
    }

    // 주어진 날짜로 유효 키워드 후보를 조회하고 숙련도 없이 후보 키와 유효 시작일을 읽는지 확인한다.
    @Test
    void candidateQueryUsesDateAndLeavesMasteryOutOfTheContract() {
        server.expect(requestTo(USER + "/candidates?learningDate=2026-09-24"))
                .andRespond(withSuccess("""
                        {"candidates":[{"key":"CUSTOM:10","text":"IT","source":"CUSTOM","type":"TOPIC",
                         "canonicalKey":"it","availableFrom":"2026-09-24"}]}
                        """, MediaType.APPLICATION_JSON));

        // 정해 둔 학습일로 요청한 뒤 결과의 공개 후보 키와 적용 시작일을 확인한다.
        var rows = client.candidates(123L, LocalDate.of(2026, 9, 24));
        assertEquals("CUSTOM:10", rows.get(0).key());
        assertEquals(LocalDate.of(2026, 9, 24), rows.get(0).availableFrom());
        server.verify();
    }

    // 필수 정렬 값이 없는 관리자 응답은 기본 0으로 읽지 않고 계약 오류가 되어야 한다.
    @Test
    void missingMandatoryFieldIsNotSilentlyConvertedToDefaultValue() {
        server.expect(requestTo(ADMIN))
                .andRespond(withSuccess("[" + ROW.replace("\"sortOrder\":0,", "") + "]", MediaType.APPLICATION_JSON));
        assertEquals(HttpStatus.BAD_GATEWAY,
                assertThrows(LanguageLearningServiceException.class, () -> client.listSystem(900L)).getStatus());
        server.verify();
    }

    // 카탈로그 배열이 null이면 빈 성공 결과로 바꾸지 않고 502를 반환하는지 확인한다.
    @Test
    void malformedResponseIsNotReturnedAsEmptyCatalog() {
        server.expect(requestTo(USER))
                .andRespond(withSuccess("{\"systemKeywords\":null,\"customKeywords\":[]}", MediaType.APPLICATION_JSON));
        assertEquals(HttpStatus.BAD_GATEWAY,
                assertThrows(LanguageLearningServiceException.class, () -> client.list(123L, "ko")).getStatus());
        server.verify();
    }

    // 키워드 중복 오류의 원격 코드와 상태를 그대로 반환하고 쓰기를 재시도하지 않는지 확인한다.
    @Test
    void remoteBusinessErrorIsPreservedAndNotRetried() {
        server.expect(requestTo(USER + "/custom"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                                .contentType(MediaType.APPLICATION_JSON)
                                .body("{\"code\":\"KEYWORD_DUPLICATED\",\"message\":\"이미 등록된 키워드입니다.\"}"));
        var error = assertThrows(LanguageLearningServiceException.class,
                ()
                        -> client.createCustom(
                                123L, new KeywordCreateRequestDto("IT", KeywordType.TOPIC, null, null, null)));
        assertEquals("KEYWORD_DUPLICATED", error.getErrorCode());
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatus());
        server.verify();
    }

    // 키워드 서비스가 503을 반환하면 같은 상태로 종료하고 추가 조회가 없는지 확인한다.
    @Test
    void serverErrorIsNotAutomaticallyRetried() {
        server.expect(requestTo(USER))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .body("{\"code\":\"TEST_UNAVAILABLE\",\"message\":\"테스트 장애\"}"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE,
                assertThrows(LanguageLearningServiceException.class, () -> client.list(123L, null)).getStatus());
        server.verify();
    }
}
