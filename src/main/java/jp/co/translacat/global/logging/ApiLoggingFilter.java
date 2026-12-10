package jp.co.translacat.global.logging;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jp.co.translacat.global.utils.SecurityUtil;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.IOException;

@Slf4j
@Component
public class ApiLoggingFilter extends OncePerRequestFilter {
    /** 민감 경로는 본문 없는 로그를 남기고, 일반 응답은 래퍼에서 기록한 뒤 요청자에게 원래 바이트를 복사한다. */
    @Override
    protected void doFilterInternal(@NotNull HttpServletRequest request, @NotNull HttpServletResponse response,
            @NotNull FilterChain chain) throws IOException, ServletException {
        // 본문을 읽기 전에 URI와 서블릿 경로를 확인한다. 인증·음성 등 민감 경로는 래퍼를 우회한다.
        String redactionLabel = sensitiveBodyLabel(request.getRequestURI());
        if (redactionLabel == null) {
            redactionLabel = sensitiveBodyLabel(request.getServletPath());
        }
        // servlet이 해석한 동일 push 경로도 가린다. URL을 직접/중복 decode하지 않는다.
        if (isPushInstallationPath(request.getServletPath())) {
            redactionLabel = "PUSH_INSTALLATION_REDACTED";
        }
        if (isInternalPushPath(request.getServletPath())) {
            redactionLabel = "PUSH_INTERNAL_REDACTED";
        }
        if (redactionLabel != null) {
            // 민감 경로는 본문과 함께 인증 주체의 원문도 로그에서 제외한다.
            String loggedUri = switch (redactionLabel) {
                case "CAMERA_TRANSLATION_REDACTED" -> "/api/v1/image-translation/[REDACTED]";
                case "PUSH_INSTALLATION_REDACTED" -> "/api/v1/users/me/push-installations/[REDACTED]";
                case "PUSH_INTERNAL_REDACTED" -> "/internal/v1/chat/push/[REDACTED]";
                case "TEXT_READINGS_REDACTED" -> "/api/v1/text-readings/japanese";
                case "SPENDING_ANALYSIS_REDACTED" -> "/api/v1/account-books/[REDACTED]/spending-analysis/[REDACTED]";
                case "WORDBOOK_REDACTED" -> "/api/v1/wordbook/[REDACTED]";
                case "IMAGE_TRANSLATION_REDACTED" -> "/api/v1/image-translation/jobs/[REDACTED]";
                case "DOCUMENT_TRANSLATION_REDACTED" -> "/api/v1/document-translations/[REDACTED]";
                case "FEATURE_ACCOUNTBOOK_REDACTED" -> "/internal/v1/accountbook/[REDACTED]";
                case "NOVEL_PROVIDER_REDACTED" -> "/internal/v1/novel-provider/[REDACTED]";
                case "NOVEL_PREPARATION_REDACTED" -> "/api/v1/admin/novel/audio-preparation/[REDACTED]";
                default -> request.getRequestURI();
            };
            log.info("[REQUEST] [{}] {} {} | Body: [{}]", "REDACTED", request.getMethod(), loggedUri, redactionLabel);
            try {
                chain.doFilter(request, response);
            } finally {
                log.info("[RESPONSE] Status: {} | Body: [{}]", response.getStatus(), redactionLabel);
            }
            return;
        }

        // multipart는 컨트롤러의 파일 스트림을 먼저 소모하지 않도록 원래 요청으로 위임한다.
        String contentType = request.getContentType();
        if (contentType != null && contentType.contains(MediaType.MULTIPART_FORM_DATA_VALUE)) {
            chain.doFilter(request, response);
            return;
        }

        // 일반 요청은 컨트롤러보다 먼저 본문을 기록해도 후속 핸들러가 다시 읽을 수 있도록 감싼다.
        CustomCachingRequestWrapper requestWrapper = new CustomCachingRequestWrapper(request);
        ContentCachingResponseWrapper responseWrapper = new ContentCachingResponseWrapper(response);

        // Controller Logic 실행 전, Request Log 출력
        this.logRequest(requestWrapper);

        try {
            // Controller에 wrapper 전달.
            // Controller 응답 데이터를 responseWrapper에 기록.
            chain.doFilter(requestWrapper, responseWrapper);
        } finally {
            // Controller Logic 실행 후, Response Log 출력
            this.logResponse(responseWrapper);

            // 로그를 남긴 뒤 래퍼가 보관하던 바이트를 원래 응답 스트림에 써야 클라이언트가 본문을 받는다.
            responseWrapper.copyBodyToResponse();
        }
    }

    // 로깅이 허용된 요청의 캐시 본문과 메서드·경로·주체를 컨트롤러 실행 전에 기록한다.
    private void logRequest(CustomCachingRequestWrapper request) {
        String uri = request.getRequestURI();
        String method = request.getMethod();
        String username = SecurityUtil.getSafeUsername();
        String body;

        // 컨트롤러 실행 전에도 래퍼가 이미 읽어 둔 본문을 사용할 수 있다.
        body = new String(request.getContentAsByteArray());

        log.info("[REQUEST] [{}] {} {} | Body: {}", username, method, uri, body);
    }

    // 캐시한 응답의 상태와 원래 바이트 길이를 기록하고 로그 본문은 200문자에서 제한한다.
    private void logResponse(ContentCachingResponseWrapper response) {
        byte[] content = response.getContentAsByteArray();
        String body = new String(content);

        // 로그 길이 제한. ( 무분별한 텍스트 대량 출력을 방지하기 위함 )
        String trimmedBody = (body.length() > 200) ? body.substring(0, 200) + "... (TRUNCATED)" : body;

        // 원본 길이 기록.
        log.info(
                "[RESPONSE] Status: {}, Length: {} bytes, Body: {}", response.getStatus(), content.length, trimmedBody);
    }

    private String sensitiveBodyLabel(String uri) {
        // 서비스 세션 응답의 계정 ID와 현재 요청의 인증 주체를 기록하지 않는다.
        if ("/internal/v1/auth/session".equals(uri) || "/internal/v1/webtoon/edge-session".equals(uri)) {
            return "FEATURE_SESSION_REDACTED";
        }
        if (uri != null && (uri.startsWith("/internal/v1/accountbook/accounts/")
                || "/internal/v1/accountbook/analysis-notifications".equals(uri))) {
            return "FEATURE_ACCOUNTBOOK_REDACTED";
        }

        if (uri != null && uri.startsWith("/internal/v1/novel-provider/")) {
            return "NOVEL_PROVIDER_REDACTED";
        }
        if (uri != null && uri.startsWith("/api/v1/admin/novel/audio-preparation/")) {
            return "NOVEL_PREPARATION_REDACTED";
        }

        // 비공개 문서 본문, 파일명과 사용자 식별자를 기록하거나 다운로드 응답을 캐시하지 않는다.
        if (uri != null && (uri.equals("/api/v1/document-translations")
                || uri.startsWith("/api/v1/document-translations/"))) {
            return "DOCUMENT_TRANSLATION_REDACTED";
        }

        // 회차의 이미지·원문·번역문과 전송 티켓을 로그에 기록하지 않는다.
        if (uri != null && (uri.equals("/api/v1/image-translation/jobs")
                || uri.startsWith("/api/v1/image-translation/jobs/"))) {
            return "IMAGE_TRANSLATION_REDACTED";
        }
        if ("/api/v1/image-translation/translations".equals(uri) || "/api/v1/image-translation/ocr-jobs".equals(uri)
                || (uri != null && uri.startsWith("/api/v1/image-translation/ocr-jobs/"))) {
            return "CAMERA_TRANSLATION_REDACTED";
        }
        // 읽기 요청·응답에는 비공개 채팅 번역문과 그 표면형이 들어간다.
        if (uri != null && uri.startsWith("/api/v1/text-readings/")) {
            return "TEXT_READINGS_REDACTED";
        }
        // 분석 코멘트·거래 근거·저장 이력은 원문과 사용자 식별자를 로그에 남기지 않는다.
        if (uri != null && uri.matches("/api/v1/account-books/[0-9]+/spending-analysis(?:/.*)?")) {
            return "SPENDING_ANALYSIS_REDACTED";
        }
        // receipt/proof/Google 증명과 접수 응답은 원문 및 사용자 식별자를 모두 가린다.
        if (uri != null
                && (uri.startsWith("/api/v1/users/me/deletion-") || uri.equals("/api/v1/account-deletion/status"))) {
            return "ACCOUNT_DELETION_REDACTED";
        }
        // 푸시 설치 proof와 provider token은 공개 등록 요청/응답 로그에서 제외한다.
        if (isPushInstallationPath(uri)) {
            return "PUSH_INSTALLATION_REDACTED";
        }
        // 내부 target 응답의 provider token도 raw/decoded 경로 모두에서 본문·URI를 가린다.
        if (isInternalPushPath(uri)) {
            return "PUSH_INTERNAL_REDACTED";
        }
        // 연결 응답의 비밀 토큰과 학습 원문·답안·전체 피드백을 요청 및 응답 로그에서 제외한다.
        if (uri.equals("/api/v1/language-learning/web-ai") || uri.startsWith("/api/v1/language-learning/web-ai/")) {
            return "WEB_AI_REDACTED";
        }
        // 비공개 문의·개인 메시지·수신자 검색에는 본문과 계정 정보를 로그에 남기지 않는다.
        if (uri.equals("/api/v1/support") || uri.startsWith("/api/v1/support/")) {
            return "SUPPORT_REDACTED";
        }

        // 게시판 비밀글·비밀번호·서명 URL을 요청 및 응답 본문 로그에서 제외한다.
        if (uri.equals("/api/v1/boards") || uri.startsWith("/api/v1/boards/")) {
            return "BOARD_REDACTED";
        }

        // 회차 원문/번역/음성은 긴 본문·개인 읽기 정보를 포함하므로 메타데이터만 기록한다.
        if (uri.matches("/api/v1/[^/]+/[^/]+/episodes(?:/.*)?")) {
            return "NOVEL_REDACTED";
        }
        // Chat 메시지/이미지/프로필과 WebSocket handshake도 본문·사용자 식별자를 기록하지 않는다.
        if (uri.equals("/api/v1/chat") || uri.startsWith("/api/v1/chat/") || uri.equals("/api/v1/admin/chat")
                || uri.startsWith("/api/v1/admin/chat/") || uri.equals("/api/v1/users/me/chat-language-settings")
                || uri.equals("/ws/chat") || uri.startsWith("/ws/chat/")) {
            return "CHAT_REDACTED";
        }
        // 현재 identity의 subject/email과 내부 요청 본문은 로그에 남기지 않는다.
        if (uri.equals("/internal/v1/chat") || uri.startsWith("/internal/v1/chat/")) {
            return "CHAT_INTERNAL_REDACTED";
        }
        if (uri.startsWith("/api/v1/auth")) {
            return "AUTH_REDACTED";
        }
        if (uri.startsWith("/api/v1/voice/")) {
            return "VOICE_REDACTED";
        }
        // Writing 응답에는 학습자 답변과 원문이 포함되므로 본문을 기록하지 않는다.
        if (uri.startsWith("/api/v1/language-learning/writing/")) {
            return "WRITING_REDACTED";
        }
        if ("/api/v1/wordbook/entries".equals(uri) || (uri != null && uri.startsWith("/api/v1/wordbook/entries/"))) {
            return "WORDBOOK_REDACTED";
        }
        return null;
    }

    private boolean isPushInstallationPath(String path) {
        return path != null
                && (path.equals("/api/v1/users/me/push-installations")
                        || path.startsWith("/api/v1/users/me/push-installations/"));
    }

    private boolean isInternalPushPath(String path) {
        return "/internal/v1/chat/push-targets/query".equals(path)
                || "/internal/v1/chat/push-installations/invalidate".equals(path);
    }
}
