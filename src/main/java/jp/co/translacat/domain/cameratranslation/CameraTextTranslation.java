package jp.co.translacat.domain.cameratranslation;

import jp.co.translacat.global.config.LocalDrainState;

import jp.co.translacat.domain.cameratranslation.CameraTranslationDtos.Mode;
import jp.co.translacat.domain.cameratranslation.CameraTranslationDtos.SegmentResult;
import jp.co.translacat.domain.cameratranslation.CameraTranslationDtos.SegmentStatus;
import jp.co.translacat.domain.cameratranslation.CameraTranslationDtos.TranslationRequest;
import jp.co.translacat.domain.cameratranslation.CameraTranslationDtos.TranslationResult;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Semaphore;

/** 촬영과 미리보기 텍스트를 같은 무상태 번역 경로에서 처리한다. */
@Service
class CameraTextTranslation implements LocalDrainState {
    private static final int MAX_CALLS_PER_WINDOW = 70;
    private static final int MAX_ACTIVE_WINDOWS = 10_000;
    private static final long WINDOW_MILLIS = 60_000L;
    private final CameraTranslationAi ai;
    private final Semaphore simultaneous = new Semaphore(8);
    private final LinkedHashMap<Long, Window> windows = new LinkedHashMap<>();

    /** 내부 번역 호출만 사용하고 OCR 작업 저장소와 독립적으로 처리한다. */
    CameraTextTranslation(CameraTranslationAi ai) {
        this.ai = ai;
    }

    /** 사용자의 표현 요청을 검증하고 같은 표현 ID 순서로 결과를 반환한다. */
    TranslationResult translate(long owner, TranslationRequest request) {
        CameraTranslationInput.validate(request);
        if (!simultaneous.tryAcquire()) {
            throw new CameraTranslationProblem(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", 1);
        }

        // 인스턴스 내에서 동시성·계정 호출량을 제한하고 모델 요청을 한 번 보낸다.
        try {
            reserve(owner, System.currentTimeMillis());
            Duration timeout = request.mode() == Mode.PREVIEW ? Duration.ofSeconds(5) : Duration.ofSeconds(10);
            return normalize(request, ai.translate(request, timeout));
        } catch (CameraTranslationAi.UpstreamFailure failure) {
            if (failure.kind() == CameraTranslationAi.FailureKind.TIMEOUT) {
                throw new CameraTranslationProblem(HttpStatus.GATEWAY_TIMEOUT, "DEADLINE_EXCEEDED");
            }
            throw CameraTranslationProblem.unavailable();
        } finally {
            simultaneous.release();
        }
    }

    // 같은 요청 ID의 응답을 표현 ID로 대조하고 원래 요청 순서로 반환한다. 누락·중복·형식 오류는 해당 표현만 실패 처리한다.
    private static TranslationResult normalize(TranslationRequest request, TranslationResult upstream) {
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

    // 동기화된 메모리 창에서 사용자 호출 한 건을 예약한다. 한도를 넘으면 다음 시작까지 남은 초를 전달한다.
    private synchronized void reserve(long owner, long now) {
        // 새 사용자를 확인하기 전에 만료한 창부터 비워 오래된 항목이 전체 용량을 점유하지 않게 한다.
        var iterator = windows.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (entry.getValue().expiresAt() > now) {
                break;
            }
            iterator.remove();
        }

        Window prior = windows.get(owner);
        if (prior == null) {
            if (windows.size() >= MAX_ACTIVE_WINDOWS) {
                throw new CameraTranslationProblem(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", 1);
            }
            windows.put(owner, new Window(now + WINDOW_MILLIS, 1));
            return;
        }

        // 기존 창의 시작 기준은 보존하고 가능한 경우에만 호출 수를 증가시킨다.
        if (prior.calls() >= MAX_CALLS_PER_WINDOW) {
            int seconds = Math.max(1, (int) ((prior.expiresAt() - now + 999) / 1_000));
            throw new CameraTranslationProblem(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", seconds);
        }
        windows.put(owner, new Window(prior.expiresAt(), prior.calls() + 1));
    }

    private record Window(long expiresAt, int calls) {
    }

    @Override
    public LocalDrainState.Kind drainKind() {
        return LocalDrainState.Kind.CAMERA;
    }

    @Override
    public synchronized boolean hasLocalState() {
        long now = System.currentTimeMillis();
        return simultaneous.availablePermits() != 8
                || windows.values().stream().anyMatch(window -> window.expiresAt() > now);
    }
}
