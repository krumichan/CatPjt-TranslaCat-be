package jp.co.translacat.domain.support;

import jp.co.translacat.domain.support.controller.*;
import jp.co.translacat.domain.support.dto.*;
import jp.co.translacat.domain.support.enums.NoticeType;
import jp.co.translacat.domain.support.exception.SupportException;
import jp.co.translacat.domain.support.service.*;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.global.config.SecurityConfig;
import jp.co.translacat.global.logging.ApiLoggingFilter;
import jp.co.translacat.global.security.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = {SupportInquiryController.class, SupportNoticeController.class,
                    SupportMessageController.class, SupportNotificationController.class},
        properties = {"cors.allowed-origin=http://localhost:3000",
                "jwt.token.secret-key=dGVzdC1zZWNyZXQta2V5LXRlc3Qtc2VjcmV0LWtleQ==",
                "jwt.token.expired.access=86400000", "jwt.token.expired.refresh=604800000"})
@Import({SecurityConfig.class, JwtFilter.class, JWTService.class, ApiLoggingFilter.class})
class SupportControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean SupportInquiryService inquiries;
    @MockitoBean SupportNoticeService notices;
    @MockitoBean SupportMessageService messages;
    @MockitoBean SupportNotificationService notifications;

    // 익명 요청이 문의·개인 메시지·알림 목록에서 401로 거절되고 업무 서비스에 도달하지 않는지 검증한다.
    @Test
    void anonymousCannotReadSupport() throws Exception {
        // 실행 및 검증
        mvc.perform(get("/api/v1/support/inquiries")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/support/messages")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/support/notifications")).andExpect(status().isUnauthorized());
        verifyNoInteractions(inquiries, messages, notifications);
    }

    // 일반 계정의 공지 발행·개인 메시지 발송·수신자 검색 요청을 403으로 차단하고 서비스 호출을 만들지 않는지 검증한다.
    @Test
    void normalUserCannotPublishNoticesSendMessagesOrSearchRecipients() throws Exception {
        // 준비
        String notice = "{\"title\":\"공지\",\"content\":\"본문\",\"noticeType\":\"URGENT\"}";
        String message = "{\"recipientId\":8,\"title\":\"안내\",\"content\":\"본문\"}";

        // 실행 및 검증
        mvc.perform(post("/api/v1/support/notices")
                            .with(actor(Role.USER))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(notice))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/support/messages")
                            .with(actor(Role.USER))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(message))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/support/recipients").with(actor(Role.USER)).param("query", "name"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(notices, messages);
    }

    // 공백인 문의 제목과 제한을 넘은 답변 본문이 입력 검사에서 400이 되며 저장 서비스가 실행되지 않는지 검증한다.
    @Test
    void blankAndOversizedInputsAreRejectedBeforePersistence() throws Exception {
        // 준비
        String blank = "{\"title\":\"  \",\"content\":\"본문\",\"category\":\"GENERAL\"}";
        String tooLong = "{\"content\":\""
                + "가".repeat(10001) + "\"}";

        // 실행 및 검증
        mvc.perform(post("/api/v1/support/inquiries")
                            .with(actor(Role.USER))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(blank))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.body.errorCode").value("SUPPORT_INVALID_REQUEST"));
        mvc.perform(post("/api/v1/support/inquiries/1/replies")
                            .with(actor(Role.USER))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(tooLong))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(inquiries);
    }

    // 목록 쿼리와 상태 변경 본문의 잘못된 열거값이 각각 400으로 종료되는지 검증한다.
    @Test
    void invalidEnumsReturnBadRequestInsteadOfServerError() throws Exception {
        // 실행 및 검증
        mvc.perform(get("/api/v1/support/inquiries").with(actor(Role.USER)).param("status", "INVALID"))
                .andExpect(status().isBadRequest());
        mvc.perform(patch("/api/v1/support/inquiries/1/status")
                            .with(actor(Role.USER))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"INVALID\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(inquiries);
    }

    // 요청에 다른 사용자 ID를 추가해도 인증 주체의 문의 목록만 조회하며 기존 응답 봉투를 유지하는지 검증한다.
    @Test
    void queryUsesAuthenticatedIdentityAndExistingEnvelope() throws Exception {
        // 준비
        when(inquiries.list(eq(7L), isNull(), eq(""), eq(0), eq(20)))
                .thenReturn(new SupportPageResponseDto<>(List.of(), 0, 20, 0, 0));

        // 실행 및 검증: 임의 userId 쿼리로 다른 계정을 지정할 수 없다.
        mvc.perform(get("/api/v1/support/inquiries").with(actor(Role.USER)).param("userId", "8"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body.items").isArray())
                .andExpect(jsonPath("$.body.page").value(0));
        verify(inquiries).list(7L, null, "", 0, 20);
    }

    // 닫힌 문의에 보낸 답변이 409와 SUPPORT_INQUIRY_CLOSED를 유지하는지 검증한다.
    @Test
    void closedInquiryErrorKeepsConflictStatus() throws Exception {
        // 준비
        when(inquiries.reply(eq(7L), eq(1L), any())).thenThrow(SupportException.closed());

        // 실행 및 검증
        mvc.perform(post("/api/v1/support/inquiries/1/replies")
                            .with(actor(Role.USER))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"content\":\"답변\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.body.errorCode").value("SUPPORT_INQUIRY_CLOSED"));
    }

    // 익명 사용자의 긴급 목록·숨김 요청이 서비스 호출 전에 모두 401로 거절되는지 검증한다.
    @Test
    void urgentAndDismissEndpointsRequireAuthentication() throws Exception {
        // 실행 및 검증
        mvc.perform(get("/api/v1/support/notices/urgent")).andExpect(status().isUnauthorized());
        mvc.perform(put("/api/v1/support/notices/12/dismiss")).andExpect(status().isUnauthorized());
        verifyNoInteractions(notices);
    }

    // 쿼리나 본문에 다른 사용자 ID가 있어도 긴급 공지 조회와 숨김 서비스에는 항상 인증된 계정 ID만 전달되는지 검증한다.
    @Test
    void usersCanFetchAndDismissOnlyAsAuthenticatedIdentity() throws Exception {
        // 준비
        when(notices.pendingUrgent(7L)).thenReturn(List.of());
        when(notices.dismiss(7L, 12L)).thenReturn(true);

        // 실행 및 검증: 쿼리와 본문의 임의 userId는 숨김 대상 계정을 바꾸지 않는다.
        mvc.perform(get("/api/v1/support/notices/urgent").with(actor(Role.USER)).param("userId", "8"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.body").isArray());
        mvc.perform(put("/api/v1/support/notices/12/dismiss")
                            .with(actor(Role.USER))
                            .param("userId", "8")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"userId\":8}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.body").value(true));
        verify(notices).pendingUrgent(7L);
        verify(notices).dismiss(7L, 12L);
    }

    // 공지 생성·수정에서 이전 중요도만 있거나 알 수 없는 공지 유형을 보내면 서비스 호출 전에 400이 되는지 검증한다.
    @Test
    void noticeTypeIsRequiredAndRejectsUnknownValues() throws Exception {
        // 준비
        String missing = "{\"title\":\"공지\",\"content\":\"본문\",\"important\":true}";
        String unknown = "{\"title\":\"공지\",\"content\":\"본문\",\"noticeType\":\"IMPORTANT\"}";

        // 실행 및 검증: 예전 필드만 보낸 요청도 일반 공지로 조용히 저장하지 않는다.
        mvc.perform(post("/api/v1/support/notices")
                            .with(actor(Role.ADMIN))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(missing))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/v1/support/notices/12")
                            .with(actor(Role.ADMIN))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(unknown))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(notices);
    }

    // 관리자의 긴급 공지 생성이 지정 DTO를 전달하고 기존 결과 봉투의 201과 현재 noticeType을 반환하는지 검증한다.
    @Test
    void administratorCreatesTypedNoticeWithoutLegacyImportanceField() throws Exception {
        // 준비
        var request = new NoticeWriteRequestDto("긴급 안내", "본문", NoticeType.URGENT);
        when(notices.create(7L, request))
                .thenReturn(new NoticeResponseDto(12L, "긴급 안내", "본문", NoticeType.URGENT, "관리자", null, null));

        // 실행 및 검증
        mvc.perform(post("/api/v1/support/notices")
                            .with(actor(Role.ADMIN))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"title\":\"긴급 안내\",\"content\":\"본문\",\"noticeType\":\"URGENT\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(201))
                .andExpect(jsonPath("$.body.noticeType").value("URGENT"))
                .andExpect(jsonPath("$.body.important").doesNotExist());
        verify(notices).create(7L, request);
    }

    // 고정 계정 7에 원하는 역할을 부여하여 MockMvc의 요청 인증 처리기로 반환한다.
    private RequestPostProcessor actor(Role role) {
        User actor = User.createLocalUser("support@test.invalid", "password", "테스트", role, "support-user");
        actor.setId(7L);
        return user(new UserPrincipal(actor));
    }
}
