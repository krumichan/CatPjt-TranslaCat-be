package jp.co.translacat.domain.screentranslation;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.HashMap;
import java.util.HashSet;
import java.util.regex.Pattern;
import java.util.List;
import java.util.UUID;

/** 선택 영역 전용 텍스트 계약. 카메라 OCR 작업이나 외부 이미지 입력은 지원하지 않는다. */
final class ScreenAiDtos {
    private ScreenAiDtos() {
    }

    record TranslationRequest(UUID requestId, Mode mode, String sourceLanguage, String targetLanguage,
            List<Segment> segments) {
    }

    enum Mode {
        STILL
    }

    record Segment(String id, String text, String context) {
    }

    record TranslationResult(UUID requestId, List<SegmentResult> segments) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record SegmentResult(String id, SegmentStatus status, String translatedText, String errorCode) {
    }

    enum SegmentStatus {
        TRANSLATED, FAILED
    }

    private static final Pattern SEGMENT_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    // 요청과 언어 방향을 먼저 확인한다. 문맥은 사용자 지정 영역 밖의 텍스트가 섞이지 않도록 받지 않는다.
    static void validate(TranslationRequest request) {
        if (request.requestId() == null || request.mode() != Mode.STILL || request.segments().isEmpty()
                || request.segments().size() > 12
                || !("ja".equals(request.sourceLanguage()) && "ko".equals(request.targetLanguage())
                || "ko".equals(request.sourceLanguage()) && "ja".equals(request.targetLanguage()))) {
            throw ScreenProblem.invalid();
        }

        // 표현 ID와 글자 수는 사용량 예약 전에 검증한다.
        var ids = new HashSet<String>();
        int total = 0;
        for (var line : request.segments()) {
            if (line.id() == null || !SEGMENT_ID.matcher(line.id()).matches() || !ids.add(line.id())
                    || line.context() != null || line.text() == null || line.text().isBlank()) {
                throw ScreenProblem.invalid();
            }
            int length = line.text().codePointCount(0, line.text().length());
            total += length;
            if (length > 500 || total > 4000) {
                throw ScreenProblem.invalid();
            }
        }
    }

    // 정산에 쓰는 API 응답은 모델이 돌려준 순서가 아닌 입력 순서로 검증한다.
    static TranslationResult normalize(TranslationRequest request, TranslationResult upstream) {
        var first = new HashMap<String, SegmentResult>();
        var duplicate = new HashSet<String>();
        // 요청에 속하는 응답만 색인화하고 처음 발견한 값과 중복 표시를 분리한다.
        if (upstream != null && request.requestId().equals(upstream.requestId()) && upstream.segments() != null) {
            for (SegmentResult segment : upstream.segments()) {
                if (segment != null && segment.id() != null && first.putIfAbsent(segment.id(), segment) != null) {
                    duplicate.add(segment.id());
                }
            }
        }

        // 검색 결과를 직접 순회하면 모델 순서가 사용자 화면에 반영되므로 요청 표현의 순서로 조립한다.
        List<SegmentResult> result = request.segments().stream().map(segment -> {
            String id = segment.id();
            if (duplicate.contains(id)) {
                return invalid(id);
            }
            // 중복을 제외한 뒤 상태별로 번역 본문과 오류 코드 조합이 계약에 맞는지 검사한다.
            var item = first.get(id);
            if (item != null
                    && item.status() == SegmentStatus.TRANSLATED
                    && item.translatedText() != null
                    && !item.translatedText().isBlank()
                    && item.translatedText().length() <= 10_000
                    && item.errorCode() == null) {
                return item;
            }
            if (item != null && item.status() == SegmentStatus.FAILED && item.translatedText() == null
                    && "SEGMENT_TEMPORARILY_UNAVAILABLE".equals(item.errorCode())) {
                return item;
            }
            return invalid(id);
        }).toList();
        return new TranslationResult(request.requestId(), result);
    }

    // 외부 모델의 잘못된 결과는 표현 단위의 고정 오류로 대체한다.
    private static SegmentResult invalid(String id) {
        return new SegmentResult(id, SegmentStatus.FAILED, null, "INVALID_MODEL_OUTPUT");
    }
}
