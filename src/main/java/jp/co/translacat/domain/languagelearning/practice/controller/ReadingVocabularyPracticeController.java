package jp.co.translacat.domain.languagelearning.practice.controller;

import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.domain.languagelearning.common.enums.PracticeDomain;
import jp.co.translacat.domain.languagelearning.practice.dto.request.PracticeAnswerSubmitRequestDto;
import jp.co.translacat.domain.languagelearning.practice.dto.response.*;
import jp.co.translacat.domain.languagelearning.practice.port.PracticeGateway.ReadingStudyAction;
import jp.co.translacat.domain.languagelearning.practice.service.PracticeFacade;
import jp.co.translacat.domain.languagelearning.practice.service.VocabularyMasteryQueryService;
import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.security.UserPrincipal;
import jp.co.translacat.global.utils.ResponseUtil;
import jp.co.translacat.global.utils.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/language-learning/practice")
@RequiredArgsConstructor
public class ReadingVocabularyPracticeController {
    private final PracticeFacade practiceFacade;
    private final VocabularyMasteryQueryService masteryQueryService;

    @GetMapping("/today")
    public ResponseDto<PracticeSetResponseDto> getToday(@AuthenticationPrincipal UserPrincipal principal,
            @RequestParam PracticeDomain domain, @RequestParam String mode) {
        return ResponseUtil.ok(practiceFacade.getToday(SecurityUtil.getLoginUserId(principal), domain, mode));
    }

    @GetMapping("/today/status")
    public ResponseDto<List<PracticeTodayModeStatusResponseDto>> getTodayStatus(
            @AuthenticationPrincipal UserPrincipal principal, @RequestParam PracticeDomain domain) {
        return ResponseUtil.ok(practiceFacade.getTodayStatus(SecurityUtil.getLoginUserId(principal), domain));
    }

    @GetMapping("/today/availability")
    public ResponseDto<List<PracticeModeAvailabilityResponseDto>> availability(
            @AuthenticationPrincipal UserPrincipal principal) {
        return ResponseUtil.ok(practiceFacade.availability(SecurityUtil.getLoginUserId(principal)));
    }

    @GetMapping("/sets/{setId}")
    public ResponseDto<PracticeSetResponseDto> getSet(
            @AuthenticationPrincipal UserPrincipal principal, @PathVariable Long setId) {
        return ResponseUtil.ok(practiceFacade.get(SecurityUtil.getLoginUserId(principal), setId));
    }

    @PostMapping("/sets/{setId}/retry-generation")
    public ResponseDto<PracticeSetResponseDto> retryGeneration(
            @AuthenticationPrincipal UserPrincipal principal, @PathVariable Long setId) {
        return ResponseUtil.ok(practiceFacade.retryGeneration(SecurityUtil.getLoginUserId(principal), setId));
    }

    @PostMapping("/questions/{questionId}/answers")
    public ResponseDto<PracticeAnswerResultResponseDto> submit(@AuthenticationPrincipal UserPrincipal principal,
            @PathVariable Long questionId, @RequestBody PracticeAnswerSubmitRequestDto request) {
        return ResponseUtil.ok(practiceFacade.submit(SecurityUtil.getLoginUserId(principal), questionId, request));
    }

    /** 독해 복습 자료를 조회한다. 별도 비용이 드는 요청은 발생하지 않는다. */
    @GetMapping("/sets/{setId}/questions/{questionId}/study")
    public ResponseDto<JsonNode> readingStudy(@AuthenticationPrincipal UserPrincipal principal,
            @PathVariable Long setId, @PathVariable Long questionId) {
        return ResponseUtil.ok(practiceFacade.readingStudy(SecurityUtil.getLoginUserId(principal),
                setId, questionId, ReadingStudyAction.GET));
    }

    /** 최초 답안 전 후리가나 보기 요청을 기록한다. */
    @PostMapping("/sets/{setId}/questions/{questionId}/study/furigana")
    public ResponseDto<JsonNode> markFurigana(@AuthenticationPrincipal UserPrincipal principal,
            @PathVariable Long setId, @PathVariable Long questionId) {
        return ResponseUtil.ok(practiceFacade.readingStudy(SecurityUtil.getLoginUserId(principal),
                setId, questionId, ReadingStudyAction.FURIGANA));
    }

    /** 제출이 확인된 지문의 문단별 번역을 요청한다. */
    @PostMapping("/sets/{setId}/questions/{questionId}/study/translations")
    public ResponseDto<JsonNode> prepareTranslation(@AuthenticationPrincipal UserPrincipal principal,
            @PathVariable Long setId, @PathVariable Long questionId) {
        return ResponseUtil.ok(practiceFacade.readingStudy(SecurityUtil.getLoginUserId(principal),
                setId, questionId, ReadingStudyAction.TRANSLATIONS));
    }

    @GetMapping("/vocabulary/mastery")
    public ResponseDto<VocabularyMasterySummaryResponseDto> vocabularyMastery(
            @AuthenticationPrincipal UserPrincipal principal) {
        return ResponseUtil.ok(masteryQueryService.get(SecurityUtil.getLoginUserId(principal)));
    }
}
