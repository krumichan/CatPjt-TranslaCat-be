package jp.co.translacat.domain.languagelearning.speaking.topic.controller;

import jp.co.translacat.domain.languagelearning.speaking.common.enums.SpeakingTopicCategory;
import jp.co.translacat.domain.languagelearning.speaking.port.SpeakingGateway;
import jp.co.translacat.domain.languagelearning.speaking.topic.dto.response.SpeakingTopicResponseDto;
import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.security.UserPrincipal;
import jp.co.translacat.global.utils.ResponseUtil;
import jp.co.translacat.global.utils.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.List;

@RestController
@RequestMapping("/api/v1/language-learning/speaking/topics")
@RequiredArgsConstructor
public class SpeakingTopicController {
    private final SpeakingGateway gateway;

    /**
     * 로그인 사용자가 선택한 학습 언어와 분류의 말하기 주제를 조회한다.
     * 언어·분류는 생략 가능하며, 결과 범위와 기본값은 LL이 결정한다.
     */
    @GetMapping
    public ResponseDto<List<SpeakingTopicResponseDto>> getTopics(@AuthenticationPrincipal UserPrincipal principal,
            @RequestParam(required = false) String learningLanguage,
            @RequestParam(required = false) SpeakingTopicCategory category) {
        // 값이 있는 필터만 넣고 인코딩해 생략과 실제 입력을 LL에서 구분할 수 있게 한다.
        var path = UriComponentsBuilder.fromPath("/topics");
        if (learningLanguage != null)
            path.queryParam("learningLanguage", learningLanguage);
        if (category != null)
            path.queryParam("category", category.name());

        return ResponseUtil.ok(gateway.list(
                SecurityUtil.getLoginUserId(principal),
                path.build().encode().toUriString(),
                SpeakingTopicResponseDto.class));
    }
}
