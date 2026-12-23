package jp.co.translacat.domain.languagelearning.speaking.audio.controller;

import jp.co.translacat.domain.languagelearning.speaking.audio.model.SpeakingAudioObject;
import jp.co.translacat.domain.languagelearning.speaking.port.SpeakingGateway;
import jp.co.translacat.global.security.UserPrincipal;
import jp.co.translacat.global.utils.SecurityUtil;

import lombok.RequiredArgsConstructor;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/language-learning/speaking/sessions/{sessionId}")
@RequiredArgsConstructor
public class SpeakingAudioController {
    private final SpeakingGateway gateway;

    @GetMapping("/audio/opening")
    public ResponseEntity<byte[]> getOpening(
            @AuthenticationPrincipal UserPrincipal principal, @PathVariable Long sessionId) {
        return response(
                gateway.audio(SecurityUtil.getLoginUserId(principal), "/sessions/" + sessionId + "/audio/opening"));
    }

    @GetMapping("/turns/{turnId}/audio/user")
    public ResponseEntity<byte[]> getUser(
            @AuthenticationPrincipal UserPrincipal principal, @PathVariable Long sessionId, @PathVariable Long turnId) {
        return response(gateway.audio(
                SecurityUtil.getLoginUserId(principal), "/sessions/" + sessionId + "/turns/" + turnId + "/audio/user"));
    }

    @GetMapping("/turns/{turnId}/audio")
    public ResponseEntity<byte[]> getAssistant(
            @AuthenticationPrincipal UserPrincipal principal, @PathVariable Long sessionId, @PathVariable Long turnId) {
        return response(gateway.audio(
                SecurityUtil.getLoginUserId(principal), "/sessions/" + sessionId + "/turns/" + turnId + "/audio"));
    }

    // LL이 반환한 개인 말하기 음원을 no-store 응답으로 내보낸다. 형식을 해석할 수 없으면 바이너리 기본값을 쓴다.
    private ResponseEntity<byte[]> response(SpeakingAudioObject audio) {
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(audio.contentType());
        } catch (Exception e) {
            mediaType = MediaType.APPLICATION_OCTET_STREAM;
        }

        // Content-Type을 확정한 뒤 원본 바이트를 내보내고 브라우저나 중간 캐시에 음원이 남지 않게 한다.
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(mediaType).body(audio.bytes());
    }
}
