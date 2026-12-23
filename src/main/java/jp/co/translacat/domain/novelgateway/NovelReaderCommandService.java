package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;

@Service
@RequiredArgsConstructor
public class NovelReaderCommandService {
    private final NovelEmbeddedService embedded;

    public record TranslationStart(String revision, String idempotencyKey, boolean retryFailed, String targetLanguage) {
        public TranslationStart(String revision, String idempotencyKey, boolean retryFailed) {
            this(revision, idempotencyKey, retryFailed, "ko");
        }
        public TranslationStart {
            targetLanguage = jp.co.translacat.novel.domain.NovelTargetLanguage.normalize(targetLanguage);
            requireToken(revision, 128);
            requireToken(idempotencyKey, 128);
        }
    }
    /** 원문 묶음 합성은 후속 문장 ID만 전달한다. 실제 원문과 연속 순서는 소설 서버에서 확인한다. */
    public record
            AudioRequest(String revision, String segmentId, String language, Integer partIndex, String targetLanguage,
                         String voice, @JsonInclude(JsonInclude.Include.NON_NULL) Integer bufferMs,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Integer retryAttempt,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String afterSegmentId,
                         @JsonInclude(JsonInclude.Include.NON_NULL) List<?> batchNextSegmentIds) {
        public AudioRequest(String revision, String segmentId, String language, Integer partIndex) {
            this(revision, segmentId, language, partIndex, "ko", null);
        }

        public AudioRequest(String revision, String segmentId, String language, Integer partIndex, String targetLanguage) {
            this(revision, segmentId, language, partIndex, targetLanguage, null);
        }

        /** 기존 호출자가 선택한 목소리를 유지하고 버퍼 정보는 생략한다. */
        public AudioRequest(String revision, String segmentId, String language, Integer partIndex, String targetLanguage,
                String voice) {
            this(revision, segmentId, language, partIndex, targetLanguage, voice, null, null, null);
        }

        /** 남은 버퍼를 전달하는 기존 호출은 앞 조각을 별도로 기다리지 않는다. */
        public AudioRequest(String revision, String segmentId, String language, Integer partIndex, String targetLanguage,
                String voice, Integer bufferMs, Integer retryAttempt) {
            this(revision, segmentId, language, partIndex, targetLanguage, voice, bufferMs, retryAttempt, null);
        }

        /** 기존 선행 문장 대기 요청은 별도 묶음 없이 처리한다. */
        public AudioRequest(String revision, String segmentId, String language, Integer partIndex, String targetLanguage,
                String voice, Integer bufferMs, Integer retryAttempt, String afterSegmentId) {
            this(revision, segmentId, language, partIndex, targetLanguage, voice, bufferMs, retryAttempt,
                    afterSegmentId, null);
        }

        /** 일본어 Qwen 첫 시도에서만 현재 문장과 다른 후속 ID를 최대 일곱 개 허용한다. */
        public AudioRequest {
            targetLanguage = jp.co.translacat.novel.domain.NovelTargetLanguage.normalize(targetLanguage);
            voice = voice == null ? "marin" : voice;
            if (!java.util.Set.of("marin", "cedar", "fish-audio-01", "fish-audio-02",
                            "qwen-prepared-01", "qwen-prepared-02").contains(voice)) {
                throw new NovelGatewayException(400, "NOVEL_AUDIO_VOICE_INVALID", false);
            }
            if ((voice.startsWith("fish-audio-") || voice.startsWith("qwen-prepared-")) && !"ja".equals(language)) {
                throw new NovelGatewayException(400, "NOVEL_AUDIO_VOICE_LANGUAGE_INVALID", false);
            }
            requireToken(revision, 128);
            requireToken(segmentId, 160);
            if (afterSegmentId != null) {
                requireToken(afterSegmentId, 160);
                // 연속 원문 Qwen 재생에서 다음 문단의 첫 조각만 조건부로 준비한다.
                if (!voice.startsWith("qwen-prepared-") || !"ja".equals(language)
                        || (partIndex != null && partIndex != 0) || segmentId.equals(afterSegmentId)) {
                    throw new NovelGatewayException(400, "NOVEL_REQUEST_INVALID", false);
                }
            }
            if (!java.util.Set.of("ja", "ko", "en").contains(language == null ? "" : language)
                    || (!"ja".equals(language) && !targetLanguage.equals(language))
                    || (partIndex != null && (partIndex < 0 || partIndex > 4095))
                    || (bufferMs != null && (bufferMs < 0 || bufferMs > 3_600_000))
                    || (retryAttempt != null && (retryAttempt < 0 || retryAttempt > 31))) {
                throw new NovelGatewayException(400, "NOVEL_REQUEST_INVALID", false);
            }

            // 단독 재생은 기존 JSON을 유지한다. 묶음 후보는 첫 조각의 명시적인 최초 요청만 받는다.
            if (batchNextSegmentIds != null) {
                if (!"ja".equals(language) || !voice.startsWith("qwen-prepared-")
                        || !Integer.valueOf(0).equals(partIndex) || !Integer.valueOf(0).equals(retryAttempt)
                        || batchNextSegmentIds.isEmpty() || batchNextSegmentIds.size() > 7) {
                    throw new NovelGatewayException(400, "NOVEL_REQUEST_INVALID", false);
                }

                // 숫자와 불리언이 문자열 ID로 자동 변환되지 않도록 JSON 원소의 실제 타입부터 검사한다.
                var seen = new HashSet<String>();
                seen.add(segmentId);
                seen.add(afterSegmentId);
                for (Object candidate : batchNextSegmentIds) {
                    if (!(candidate instanceof String id) || !id.matches("[A-Za-z0-9_-]{1,128}") || !seen.add(id)) {
                        throw new NovelGatewayException(400, "NOVEL_REQUEST_INVALID", false);
                    }
                }
                batchNextSegmentIds = List.copyOf(batchNextSegmentIds);
            }
        }
    }
    public record RepairRequest(String revision, String idempotencyKey, String segmentId) {
        public RepairRequest {
            requireToken(revision, 128);
            requireToken(idempotencyKey, 128);
            if (segmentId != null)
                requireToken(segmentId, 160);
        }
    }

    public JsonNode repair(long actor, NovelReaderAddress address, String jobId, RepairRequest request) {
        requireToken(jobId, 128);
        return embedded.repair(actor, address, jobId, request);
    }

    public record GlossaryUpdate(String expectedVersion, java.util.Map<String, String> terms, String targetLanguage) {
        public GlossaryUpdate(String expectedVersion, java.util.Map<String, String> terms) {
            this(expectedVersion, terms, "ko");
        }
        public GlossaryUpdate {
            targetLanguage = jp.co.translacat.novel.domain.NovelTargetLanguage.normalize(targetLanguage);
            requireToken(expectedVersion, 128);
            if (terms == null || terms.size() > 100
                    || terms.entrySet().stream().anyMatch(entry
                            -> entry.getKey() == null || entry.getValue() == null || entry.getKey().isBlank()
                                    || entry.getValue().isBlank() || entry.getKey().length() > 128
                                    || entry.getValue().length() > 128)) {
                throw new NovelGatewayException(400, "NOVEL_GLOSSARY_INVALID", false);
            }
            terms = java.util.Map.copyOf(terms);
        }
    }

    public JsonNode start(long actor, NovelReaderAddress address, TranslationStart request) {
        return embedded.start(actor, address, request);
    }
    public JsonNode cancel(long actor, NovelReaderAddress address, String jobId) {
        // 취소도 조회와 같은 작업 ID 경계를 적용한다. 소유권·완료 상태는 소설 서비스가 검증한다.
        if (jobId == null || !jobId.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new NovelGatewayException(400, "NOVEL_REQUEST_INVALID", false);
        }
        return embedded.cancel(actor, address, jobId);
    }
    public JsonNode audio(long actor, NovelReaderAddress address, AudioRequest request) {
        return embedded.audio(actor, address, request);
    }
    public JsonNode glossary(long actor, NovelReaderAddress address, GlossaryUpdate request) {
        return embedded.glossary(actor, address, request);
    }

    private static void requireToken(String value, int max) {
        if (value == null || value.isEmpty() || value.length() > max || !value.matches("[A-Za-z0-9:_-]+")) {
            throw new NovelGatewayException(400, "NOVEL_REQUEST_INVALID", false);
        }
    }
}
