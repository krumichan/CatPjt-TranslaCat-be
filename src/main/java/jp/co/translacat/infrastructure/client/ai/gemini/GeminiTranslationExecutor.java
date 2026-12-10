package jp.co.translacat.infrastructure.client.ai.gemini;

import jp.co.translacat.domain.novel.translation.model.Translatable;
import jp.co.translacat.global.utils.BatchProcessor;
import jp.co.translacat.global.utils.JsonParser;
import jp.co.translacat.infrastructure.client.ai.common.AbstractTranslationExecutor;
import jp.co.translacat.infrastructure.client.ai.common.TranslationType;
import jp.co.translacat.infrastructure.client.ai.server.AiRuleType;
import jp.co.translacat.infrastructure.client.ai.util.AiResponseUtil;
import jp.co.translacat.infrastructure.scraping.syosetu.constant.AiGeminiConstant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.Recover;
import org.springframework.retry.annotation.Retryable;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Semaphore;

@Slf4j
@Component
@RequiredArgsConstructor
public class GeminiTranslationExecutor extends AbstractTranslationExecutor {
    private final AiGeminiClient aiGeminiClient;
    private final JsonParser jsonParser;
    private final BatchProcessor batchProcessor;

    private final Semaphore geminiSemaphore = new Semaphore(10);

    @Override
    @Retryable(retryFor = {Exception.class}, maxAttempts = 3,
            backoff = @Backoff(delay = 100, multiplier = 1.5, maxDelay = 500), recover = "recoverTranslation")
    public <T extends Translatable> List<T> executeTranslation(List<T> sourceList, AiRuleType rule) {
        return this.executeTranslation(sourceList, rule, null);
    }

    /** 기존 Gemini 호출 경로에서 규칙별 청크 크기로 병렬 번역한다. 각 청크의 출력을 부모 클래스에서 검증하고 정렬 기준이 있으면 적용한다. */
    @Override
    public <T extends Translatable> List<T> executeTranslation(
            List<T> sourceList, AiRuleType rule, Comparator<T> comparator) {
        log.info("[Gemini-Direct] Internal parallel processing with sorting. Size: {}", sourceList.size());
        AiGeminiConstant.InternalInfo info = AiGeminiConstant.internalMap.get(rule);

        // 규칙의 배치 크기를 확정한 뒤 각 청크를 동일 부모 검증 경로에 넘긴다.
        return batchProcessor.processParallel(sourceList, info.batchSize(), batch -> {
            try {
                return super.executeTranslation(batch, rule);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, comparator);
    }

    /** Gemini의 문자열 배열 응답을 역직렬화한다. 실패한 청크는 기존 진단을 기록한 뒤 빈 결과를 반환한다. */
    @Override
    protected List<String> doTranslate(List<String> texts, AiRuleType rule) {
        String requestJson = "";
        String responseJson = "";

        try {
            this.semaphoreAcquire();

            // 세마포어를 얻은 청크부터 문자열을 JSON으로 변환한다.
            requestJson = jsonParser.toJson(texts);

            // 정해진 응답 스키마를 사용해 호출하고 반환값에서 JSON 배열만 추출한다.
            AiGeminiConstant.InternalInfo info = AiGeminiConstant.internalMap.get(rule);
            String response = aiGeminiClient.call(info.rule(), requestJson, AiGeminiConstant.STRING_LIST_SCHEMA);
            responseJson = AiResponseUtil.extractJsonArray(response);

            // 문자열 목록을 만든 뒤 개수와 텍스트 검증은 호출한 부모 경로에서 수행한다.
            return jsonParser.parseToList(responseJson, String.class);

        } catch (Exception e) {
            log.error("Translation Executor batch processing failed!");
            log.error("- Request JSON: {}", requestJson);
            log.error("- Response Cleaned: {}", responseJson);
            log.error("- Target Batch: {}", texts, e);

            return Collections.emptyList();
        } finally {
            this.semaphoreRelease();
        }
    }

    @Recover
    public <T extends Translatable> List<T> recoverTranslation(Exception e, List<T> batch, String rule) {
        log.error("[Gemini-Direct] Finally failed after retries! Reason: {}", e.getMessage());
        return Collections.emptyList();
    }

    @Override
    public TranslationType getSupportedType() {
        return TranslationType.DIRECT_GEMINI;
    }

    @Override
    protected String getProviderName() {
        return "Gemini-Direct-Client";
    }

    private void semaphoreAcquire() throws InterruptedException {
        try {
            geminiSemaphore.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Gemini processing interrupted", e);
            throw e;
        }
    }

    private void semaphoreRelease() {
        geminiSemaphore.release();
    }
}
