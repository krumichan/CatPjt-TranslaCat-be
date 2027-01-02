package jp.co.translacat.domain.screentranslation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import jp.co.translacat.domain.screentranslation.ScreenAiDtos.Mode;
import jp.co.translacat.domain.screentranslation.ScreenAiDtos.Segment;
import jp.co.translacat.domain.screentranslation.ScreenAiDtos.SegmentResult;
import jp.co.translacat.domain.screentranslation.ScreenAiDtos.SegmentStatus;
import jp.co.translacat.domain.screentranslation.ScreenAiDtos.TranslationRequest;
import jp.co.translacat.domain.screentranslation.ScreenAiDtos.TranslationResult;
import jp.co.translacat.domain.screentranslation.ScreenTranslationUsage.Usage;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.dto.ResponseDto;
import org.springframework.beans.factory.annotation.Value;
import jp.co.translacat.global.security.UserPrincipal;
import jp.co.translacat.global.utils.ResponseUtil;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/** 화면 번역 전용 사용량을 적용한 후 선택 영역의 텍스트만 기존 AI 서비스로 보낸다. */
@RestController
@ConditionalOnProperty(prefix = "translacat.screen-ai", name = "enabled", havingValue = "true")
@RequestMapping(value = "/api/v1/screen-translation", produces = MediaType.APPLICATION_JSON_VALUE)
class ScreenTranslationController {
    private final ScreenTranslationUsage usage;
    private final ScreenAiClient ai;
    private final UserRepository users;
    private final boolean adminOnly;
    private final Semaphore capacity = new Semaphore(8);

    // 카메라 컨트롤러의 내장 여부와 독립적으로 텍스트 계약만 공유한다.
    ScreenTranslationController(ScreenTranslationUsage usage, ScreenAiClient ai, UserRepository users,
            @Value("${translacat.screen-ai.admin-only:true}") boolean adminOnly) {
        this.usage = usage;
        this.ai = ai;
        this.users = users;
        this.adminOnly = adminOnly;
    }

    record Line(String id, String text) {
    }

    record Selection(UUID requestId, String sourceLanguage, String targetLanguage, List<Line> segments) {
    }

    record Result(UUID requestId, List<SegmentResult> segments, Usage usage) {
    }

    /**
     * 로그인한 계정의 이번 달 사용량과 서버가 정한 한도를 조회한다.
     *
     * @param principal 인증된 회원 또는 관리자
     * @return 다음 초기화 시각과 호출·글자 사용량
     */
    @GetMapping("/usage")
    public ResponseEntity<ResponseDto<Usage>> current(@AuthenticationPrincipal UserPrincipal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ResponseUtil.ok(usage.current(owner(principal))));
    }

    /**
     * 요청 식별자를 계정별로 한 번 예약하고 성공한 표현의 입력 글자 수만 정산한다.
     *
     * @param principal 사용량을 기록할 로그인 계정
     * @param selection 한 방향의 선택 영역 원문 목록
     * @return 입력과 같은 순서의 결과와 정산 직후 사용량
     */
    @PostMapping(value = "/translations", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ResponseDto<Result>> translate(@AuthenticationPrincipal UserPrincipal principal,
            @RequestBody Selection selection) {
        long owner = owner(principal);
        TranslationRequest input = validate(selection);
        int characters = input.segments().stream().mapToInt(ScreenTranslationController::length).sum();
        if (!capacity.tryAcquire()) {
            throw new ScreenProblem(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", 2);
        }

        try {
            // 계정 잠금이 해제되고 예약이 커밋된 뒤에만 AI 호출을 시작한다.
            usage.reserve(owner, input.requestId(), characters);
            TranslationResult output;
            try {
                output = ScreenAiDtos.normalize(input, ai.translate(input, Duration.ofSeconds(10)));
            } catch (RuntimeException failure) {
                usage.finish(owner, input.requestId(), 0);
                if (failure instanceof ScreenAiClient.UpstreamFailure upstream
                        && upstream.kind() == ScreenAiClient.FailureKind.TIMEOUT) {
                    throw new ScreenProblem(HttpStatus.GATEWAY_TIMEOUT, "DEADLINE_EXCEEDED");
                }
                throw ScreenProblem.unavailable();
            }

            // 응답 ID, 순서, 중복과 내용 검사를 통과한 표현만 차감한다.
            int charged = 0;
            for (int i = 0; i < output.segments().size(); i++) {
                if (output.segments().get(i).status() == SegmentStatus.TRANSLATED) {
                    charged += length(input.segments().get(i));
                }
            }
            Usage current = usage.finish(owner, input.requestId(), charged);
            var result = new Result(output.requestId(), output.segments(), current);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ResponseUtil.ok(result));
        } finally {
            capacity.release();
        }
    }

    // 파일럿에서는 매번 현재 관리자 권한을 확인한다. 계정 잠금은 예약 트랜잭션에서도 다시 검사한다.
    private long owner(UserPrincipal principal) {
        if (principal == null || principal.getId() == null) {
            throw new ScreenProblem(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED");
        }

        if (adminOnly && (principal.user().getAuthority() != Role.ADMIN || users.findById(principal.getId())
                .filter(user -> user.isActiveAccount() && user.getAuthority() == Role.ADMIN).isEmpty())) {
            throw new ScreenProblem(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED");
        }
        return principal.getId();
    }

    // 화면 번역에서는 일한·한일만 허용한다. 화면 문맥과 임의의 모델 옵션은 전송하지 않는다.
    private static TranslationRequest validate(Selection input) {
        if (input == null || input.segments() == null || input.segments().size() > 12
                || input.segments().stream().anyMatch(line -> line == null)
                || !("ja".equals(input.sourceLanguage()) || "ko".equals(input.sourceLanguage()))) {
            throw ScreenProblem.invalid();
        }

        var segments = input.segments().stream().map(line -> new Segment(line.id(), line.text(), null)).toList();
        var request = new TranslationRequest(input.requestId(), Mode.STILL,
                input.sourceLanguage(), input.targetLanguage(), segments);
        ScreenAiDtos.validate(request);
        return request;
    }

    // 보조 평면 문자는 UTF-16 길이와 무관하게 한 글자로 집계한다.
    private static int length(Segment segment) {
        return segment.text().codePointCount(0, segment.text().length());
    }
}
