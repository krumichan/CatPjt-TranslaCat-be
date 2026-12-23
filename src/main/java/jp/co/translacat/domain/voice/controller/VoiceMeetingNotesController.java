package jp.co.translacat.domain.voice.controller;

import jp.co.translacat.domain.voice.model.VoiceMeetingNotes;
import jp.co.translacat.domain.voice.service.VoiceMeetingNotesService;
import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.security.UserPrincipal;
import jp.co.translacat.global.utils.ResponseUtil;
import jp.co.translacat.global.utils.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/voice/sessions")
@PreAuthorize("hasAnyRole('USER','ADMIN')")
@RequiredArgsConstructor
public class VoiceMeetingNotesController {
    private final VoiceMeetingNotesService service;

    /**
     * 인증 계정의 지정 세션을 현재 확정된 원문까지 정리한다. 세션 종료나 이력 저장 상태는 변경하지 않는다.
     * @param principal 인증 대상
     * @param sessionId 요약할 Voice 세션 ID
     * @param request 저장하지 않고 끝난 세션의 화면에 남은 확정 원문. 다른 경우 null
     * @return 개요, 상세 논의, 결정·후속 작업·미결 항목을 포함하는 회의록
     */
    @PostMapping("/{sessionId}/meeting-notes")
    public ResponseDto<VoiceMeetingNotes.Result> generate(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable String sessionId,
            @RequestBody(required = false) VoiceMeetingNotes.Request request) {
        return ResponseUtil.ok(service.generate(SecurityUtil.getLoginUserId(principal), sessionId, request));
    }
}
