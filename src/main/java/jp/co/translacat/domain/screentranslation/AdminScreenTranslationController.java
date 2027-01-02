package jp.co.translacat.domain.screentranslation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.security.UserPrincipal;
import jp.co.translacat.global.utils.ResponseUtil;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** 관리자에게만 기기용 GGUF 두 종의 서버 실행을 제공한다. 선택 영역 AI의 과금 경로와 분리한다. */
@RestController
@ConditionalOnProperty(prefix = "translacat.screen-server", name = "enabled", havingValue = "true")
@RequestMapping(value = "/api/v1/admin/screen-translation", produces = MediaType.APPLICATION_JSON_VALUE,
        consumes = MediaType.APPLICATION_JSON_VALUE)
public class AdminScreenTranslationController {
    private final ScreenModelRuntime runtime;
    private final UserRepository users;

    // 전역 관리자 경로 검사 외에 각 동작에서 최신 계정 상태를 확인한다.
    AdminScreenTranslationController(ScreenModelRuntime runtime, UserRepository users) {
        this.runtime = runtime;
        this.users = users;
    }

    record Selection(String model) {
    }

    record Input(UUID generation, UUID requestId, String sourceLanguage, String text) {
    }

    record Answer(UUID requestId, String translatedText) {
    }

    record Release(UUID generation) {
    }

    /**
     * 선택한 모델의 준비가 끝나면 해당 탭에서 사용할 식별자를 반환한다.
     *
     * @param principal 현재 관리자
     * @param selection basic 또는 game
     * @return 선택 모델과 세대
     */
    @PostMapping("/load")
    public ResponseEntity<ResponseDto<ScreenModelRuntime.Ticket>> load(
            @AuthenticationPrincipal UserPrincipal principal, @RequestBody Selection selection) {
        var ticket = runtime.select(admin(principal), selection.model());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ResponseUtil.ok(ticket));
    }

    /**
     * 선택한 모델로 한 문구를 반대 언어로 번역한다.
     *
     * @param principal 현재 관리자
     * @param input 모델 세대와 원문 언어, 요청 ID, OCR 원문
     * @return 요청 ID와 번역문
     */
    @PostMapping("/translations")
    public ResponseEntity<ResponseDto<Answer>> translate(
            @AuthenticationPrincipal UserPrincipal principal, @RequestBody Input input) {
        long owner = admin(principal);
        if (input.requestId() == null || input.generation() == null) {
            throw ScreenProblem.invalid();
        }
        String text = runtime.translate(owner, input.generation(), input.sourceLanguage(), input.text());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ResponseUtil.ok(new Answer(input.requestId(), text)));
    }

    /**
     * 현재 선택이 유효할 때만 모델을 해제한다.
     *
     * @param principal 현재 관리자
     * @param release 해제할 세대
     * @return 해제를 마친 빈 응답
     */
    @PostMapping("/unload")
    public ResponseEntity<Void> unload(@AuthenticationPrincipal UserPrincipal principal, @RequestBody Release release) {
        runtime.release(admin(principal), release.generation());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    // 클라이언트가 보낸 역할과 사용자 ID는 사용하지 않는다. 권한 회수도 다음 요청부터 적용한다.
    private long admin(UserPrincipal principal) {
        if (principal == null || principal.getId() == null || principal.user().getAuthority() != Role.ADMIN
                || users.findById(principal.getId())
                        .filter(user -> user.isActiveAccount() && user.getAuthority() == Role.ADMIN).isEmpty()) {
            throw new ScreenProblem(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED");
        }
        return principal.getId();
    }
}
