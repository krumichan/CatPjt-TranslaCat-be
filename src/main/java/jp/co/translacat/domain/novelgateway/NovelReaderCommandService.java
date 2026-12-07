package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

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
    /** 새 클라이언트는 남은 버퍼, 재시도 번호, 완료를 기다릴 직전 원문 문단을 선택적으로 전달한다. */
    public record
            AudioRequest(String revision, String segmentId, String language, Integer partIndex, String targetLanguage,
                         String voice, @JsonInclude(JsonInclude.Include.NON_NULL) Integer bufferMs,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Integer retryAttempt,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String afterSegmentId) {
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
