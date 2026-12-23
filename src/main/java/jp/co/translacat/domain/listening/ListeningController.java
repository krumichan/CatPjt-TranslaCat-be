package jp.co.translacat.domain.listening;

import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.security.UserPrincipal;
import jp.co.translacat.global.utils.ResponseUtil;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** 로그인한 계정의 듣기 콘텐츠와 복습 기록을 전용 내부 API로 연결한다. */
@RestController
@ConditionalOnProperty(name = "listening.enabled", havingValue = "true")
@RequestMapping(path = "/api/v1/listening", produces = MediaType.APPLICATION_JSON_VALUE)
class ListeningController {
    private final ListeningClient client;
    private final ListeningLifecycle lifecycle;

    ListeningController(ListeningClient client, ListeningLifecycle lifecycle) {
        this.lifecycle = lifecycle;
        this.client = client;
    }

    /** 공개가 완료된 회차와 자막을 가져온다. */
    @GetMapping("/catalog")
    ResponseEntity<ResponseDto<JsonNode>> catalog(@AuthenticationPrincipal UserPrincipal principal) {
        return response(client.send(owner(principal), HttpMethod.GET, "/catalog", null));
    }

    /** 다른 사용자의 식별자를 요청에서 받지 않는다. */
    @GetMapping("/marks")
    ResponseEntity<ResponseDto<JsonNode>> marks(@AuthenticationPrincipal UserPrincipal principal) {
        return response(client.send(owner(principal), HttpMethod.GET, "/marks", null));
    }

    /** 특정 대사를 보관함 또는 복습 목록에 넣거나 뺀다. */
    @PutMapping(path = "/marks", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<ResponseDto<JsonNode>> set(
            @AuthenticationPrincipal UserPrincipal principal,
            @RequestBody Mark mark) {
        return response(lifecycle.set(owner(principal), mark));
    }

    /** 현재 계정의 듣기 표시만 일괄 제거한다. */
    @DeleteMapping("/marks")
    ResponseEntity<ResponseDto<JsonNode>> clear(@AuthenticationPrincipal UserPrincipal principal) {
        return response(client.send(owner(principal), HttpMethod.DELETE, "/marks", null));
    }

    /** 인증된 사용자의 내부 식별자만 전달한다. */
    private static long owner(UserPrincipal principal) {
        if (principal == null || principal.getId() == null || principal.getId() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        return principal.getId();
    }

    /** 계정별 응답이 공유 캐시에 남지 않게 한다. */
    private static ResponseEntity<ResponseDto<JsonNode>> response(JsonNode value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ResponseUtil.ok(value));
    }

    /** 사용자 식별 정보 없이 대사별 최종 상태만 받는다. */
    record Mark(String episode, Integer line, String kind, Boolean enabled) {}
}
