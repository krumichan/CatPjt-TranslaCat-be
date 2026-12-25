package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayTrace;
import jp.co.translacat.novel.application.CatalogFacade;
import jp.co.translacat.novel.application.NovelFacade;
import jp.co.translacat.novel.application.RequestTrace;
import jp.co.translacat.novel.domain.CatalogModels;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.NovelProblem;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.function.Supplier;

/** 내장 모드에서만 Spring 리더와 카탈로그를 같은 JVM에서 호출한다. */
@Service
@ConditionalOnProperty(prefix = "novel.gateway", name = "native-enabled", havingValue = "false", matchIfMissing = true)
public class NovelEmbeddedService implements NovelGateway {
    private final NovelFacade reader;
    private final CatalogFacade catalog;
    private final ObjectMapper json;

    /** 기존 모드는 내장 구현 두 개가 모두 있어야 기동한다. */
    public NovelEmbeddedService(NovelFacade reader, CatalogFacade catalog, ObjectMapper json) {
        this.reader = reader;
        this.catalog = catalog;
        this.json = json;
    }

    @Override
    public JsonNode reader(long actor, NovelReaderAddress address) {
        return call(() -> reader.reader(key(address), actor).observed());
    }

    /** 원문과 번역 표시를 조회한다. 명시 언어는 두 구현에서 같은 값으로 정규화한다. */
    @Override
    public JsonNode reader(long actor, NovelReaderAddress address, String targetLanguage) {
        return call(() -> reader.reader(key(address), actor, targetLanguage).observed());
    }

    /** 검증된 회차와 작업 ID에 대한 현재 번역 상태를 읽는다. */
    @Override
    public JsonNode status(long actor, NovelReaderAddress address, String jobId) {
        return call(() -> reader.status(key(address), actor, jobId).observed());
    }

    /** 공개 요청의 revision과 멱등 키를 선택한 writer에 그대로 전달한다. */
    @Override
    public JsonNode start(long actor, NovelReaderAddress address, NovelReaderCommandService.TranslationStart request) {
        // 내장 한국어 경로는 기존 호출을 유지하고, 다른 대상 언어를 명시한 경우에만 언어 인자를 추가한다.
        return call(() -> ("ko".equals(request.targetLanguage())
                ? reader.start(
                        key(address),
                        actor,
                        request.revision(),
                        request.idempotencyKey(),
                        request.retryFailed())
                : reader.start(
                        key(address),
                        actor,
                        request.revision(),
                        request.idempotencyKey(),
                        request.retryFailed(),
                        request.targetLanguage()))
                .observed());
    }

    /** 원래 작업의 실패 구간만 재요청한다. 실패 상태와 소유권은 선택한 서비스가 판정한다. */
    @Override
    public JsonNode repair(
            long actor, NovelReaderAddress address, String jobId, NovelReaderCommandService.RepairRequest request) {
        return call(() -> reader
                .repair(
                        key(address),
                        actor,
                        jobId,
                        request.revision(),
                        request.idempotencyKey(),
                        request.segmentId())
                .observed());
    }

    /** 같은 회차의 원래 작업을 취소한다. */
    @Override
    public JsonNode cancel(long actor, NovelReaderAddress address, String jobId) {
        return call(() -> reader.cancel(key(address), actor, jobId).observed());
    }

    @Override
    public JsonNode glossary(long actor, NovelReaderAddress address) {
        return call(() -> reader.glossary(key(address), actor));
    }

    /** 사용자의 회차·언어별 사전과 현재 갱신 버전을 읽는다. */
    @Override
    public JsonNode glossary(long actor, NovelReaderAddress address, String targetLanguage) {
        return call(() -> reader.glossary(key(address), actor, targetLanguage));
    }

    /** 공개 입력의 예상 사전 버전을 전달한다. 선택한 writer가 충돌을 판정한다. */
    @Override
    public JsonNode glossary(long actor, NovelReaderAddress address, NovelReaderCommandService.GlossaryUpdate request) {
        return call(() -> "ko".equals(request.targetLanguage())
                ? reader.glossary(key(address), actor, request.expectedVersion(), request.terms())
                : reader.glossary(
                        key(address), actor, request.expectedVersion(), request.terms(), request.targetLanguage()));
    }

    /** 회차 낭독의 오디오와 공개 캐시 상태를 반환한다. 공급자 오류는 기존 게이트웨이 규칙으로 전파한다. */
    @Override
    public JsonNode audio(long actor, NovelReaderAddress address, NovelReaderCommandService.AudioRequest request) {
        // 이전 버전의 허용 목록은 내장 모드에서만 사용한다.
        String voice = request.voice();
        String language = request.language();
        if (!java.util.Set.of("marin", "cedar", "fish-audio-01", "fish-audio-02",
                        "qwen-prepared-01", "qwen-prepared-02").contains(voice)) {
            throw new NovelGatewayException(400, "NOVEL_AUDIO_VOICE_INVALID", false);
        }
        if ((voice.startsWith("fish-audio-") || voice.startsWith("qwen-prepared-")) && !"ja".equals(language)) {
            throw new NovelGatewayException(400, "NOVEL_AUDIO_VOICE_LANGUAGE_INVALID", false);
        }

        // 내장 엔진은 앞 조각의 완료를 보장할 수 없으므로 일반 재생 요청을 기다린다.
        if (request.afterSegmentId() != null) {
            throw new NovelGatewayException(409, "NOVEL_AUDIO_READ_AHEAD_UNAVAILABLE", false);
        }

        // 기존 내장 Facade의 한국어 기본 호출과 대상 언어 지정 호출을 구분한다.
        return call(() -> "ko".equals(request.targetLanguage())
                ? reader.audio(
                        key(address), actor, request.revision(), request.segmentId(), request.language(),
                        request.partIndex() == null ? 0 : request.partIndex())
                : reader.audio(
                        key(address), actor, request.revision(), request.segmentId(), request.language(),
                        request.partIndex() == null ? 0 : request.partIndex(), request.targetLanguage()));
    }

    /**
     * 이미 준비한 원문을 카탈로그 시작 요청과 연결한다. 원문은 내장 서비스 경로에서만 사용된다.
     */
    public JsonNode catalogStart(long actor, String platform, NovelCatalogRequest request, JsonNode source) {
        return catalogStart(actor, platform, request, () -> source);
    }

    /** 내장 원문 공급자를 실행한 후 카탈로그 작업을 시작한다. */
    @Override
    public JsonNode catalogStart(long actor, String platform, NovelCatalogRequest request, Supplier<JsonNode> source) {
        // 기존 내장 경로의 원문 호출과 오류 순서를 유지한다.
        JsonNode raw = source.get();
        return call(() -> {
            // 원문을 확보한 후 선택 조건과 원문 응답을 내장 작업 입력으로 변환한다.
            CatalogModels.Selector selector = json.convertValue(request.selector(), CatalogModels.Selector.class);
            CatalogModels.SourcePage page = json.convertValue(raw, CatalogModels.SourcePage.class);
            return catalog.start(actor, platform, new CatalogModels.Start(selector, request.idempotencyKey(), page));
        });
    }

    /**
     * 검증된 현재 사용자와 카탈로그 식별자로 기존 작업 상태를 조회한다.
     * @return 설정된 소설 서비스에서 읽은 카탈로그 스냅샷. 새 작업을 시작하지 않는다.
     */
    @Override
    public JsonNode catalogStatus(long actor, String platform, String id) {
        // 내장 서비스는 플랫폼이 유효할 때만 카탈로그 소유권을 판정하기 위한 사용자와 ID를 받는다.
        NovelCatalogRequest.platform(platform);
        return call(() -> catalog.snapshot(actor, NovelCatalogRequest.token(id)));
    }

    /** 기존 카탈로그와 작품 식별자에 대해 입력의 재시도 키를 전달한다. */
    @Override
    public JsonNode catalogRetry(
            long actor, String platform, String id, String item, NovelCatalogRequest.Retry request) {
        // 내장 서비스에는 URL을 조립하지 않고, 같은 검증된 식별자와 요청 키를 전달한다.
        NovelCatalogRequest.platform(platform);
        return call(() -> catalog.retry(
                actor,
                NovelCatalogRequest.token(id),
                NovelCatalogRequest.token(item),
                new CatalogModels.Retry(request.idempotencyKey())));
    }

    /**
     * 설정된 소설 서비스에서 현재 사용자의 카탈로그 작업에 취소를 요청한다.
     * @return 대상 서비스가 취소를 반영한 작업 스냅샷
     */
    @Override
    public JsonNode catalogCancel(long actor, String platform, String id) {
        // 내장 경로에서도 지원 플랫폼을 먼저 검사해 유효한 작업 식별자에 대해서만 취소를 요청한다.
        NovelCatalogRequest.platform(platform);
        return call(() -> catalog.cancel(actor, NovelCatalogRequest.token(id)));
    }

    private EpisodeKey key(NovelReaderAddress address) {
        return new EpisodeKey(address.platform(), address.novel(), address.episode());
    }

    // 내장 호출 전 요청 추적값을 설정하고, 업무·입력 실패만 공개 게이트웨이 오류로 변환한다.
    private JsonNode call(Supplier<?> command) {
        // 같은 JVM의 소설 기능을 호출한다. actor와 ADMIN 검증은 공개 facade가 담당한다.
        try {
            // HTTP 상관 ID를 내장 모듈과 비동기 작업의 저장 trace에 연결한다.
            RequestTrace.begin(NovelGatewayTrace.validatedCurrentId());
            return json.valueToTree(command.get());
        } catch (NovelProblem problem) {
            throw new NovelGatewayException(problem.status(), problem.code(), problem.retryable());
        } catch (IllegalArgumentException problem) {
            throw new NovelGatewayException(400, "NOVEL_REQUEST_INVALID", false);
        } finally {
            // 성공·실패 모두에서 요청 스레드의 추적값을 정리한다.
            RequestTrace.clear();
        }
    }
}
