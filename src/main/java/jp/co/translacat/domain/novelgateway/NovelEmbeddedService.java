package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayTrace;
import jp.co.translacat.infrastructure.novel.client.NovelServiceClient;
import jp.co.translacat.novel.application.CatalogFacade;
import jp.co.translacat.novel.application.NovelFacade;
import jp.co.translacat.novel.application.RequestTrace;
import jp.co.translacat.novel.domain.CatalogModels;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.NovelProblem;
import jp.co.translacat.novel.domain.NovelTargetLanguage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/** Core에서 검증한 주체를 기존 내장 서비스 또는 명시적으로 선택한 소설 서비스에 전달한다. */
@Service
public class NovelEmbeddedService {
    private final NovelFacade reader;
    private final CatalogFacade catalog;
    private final ObjectMapper json;
    private final NovelServiceClient remote;

    public NovelEmbeddedService(NovelFacade reader, CatalogFacade catalog, ObjectMapper json) {
        this(reader, catalog, json, Optional.empty());
    }

    /** 요청마다 writer를 고정한다. 원격 장애 뒤 내장 서비스로 같은 쓰기를 재시도하지 않는다. */
    @Autowired
    public NovelEmbeddedService(NovelFacade reader, CatalogFacade catalog, ObjectMapper json,
            Optional<NovelServiceClient> remote) {
        this.reader = reader;
        this.catalog = catalog;
        this.json = json;
        this.remote = remote.orElse(null);
    }

    public JsonNode reader(long actor, NovelReaderAddress address) {
        if (remote != null) {
            return remote.get(actor, remotePath(address) + "/reader");
        }
        return call(() -> reader.reader(key(address), actor).observed());
    }

    /** 원문과 번역 표시를 조회한다. 명시 언어는 두 구현에서 같은 값으로 정규화한다. */
    public JsonNode reader(long actor, NovelReaderAddress address, String targetLanguage) {
        if (remote != null) {
            return remote.get(actor, remotePath(address) + "/reader", target(targetLanguage));
        }
        return call(() -> reader.reader(key(address), actor, targetLanguage).observed());
    }

    /** 검증된 회차와 작업 ID에 대한 현재 번역 상태를 읽는다. */
    public JsonNode status(long actor, NovelReaderAddress address, String jobId) {
        if (remote != null) {
            return remote.get(actor, remotePath(address) + "/translations/" + jobId);
        }
        return call(() -> reader.status(key(address), actor, jobId).observed());
    }

    /** 공개 요청의 revision과 멱등 키를 선택한 writer에 그대로 전달한다. */
    public JsonNode start(long actor, NovelReaderAddress address, NovelReaderCommandService.TranslationStart request) {
        if (remote != null) {
            return remote.post(actor, remotePath(address) + "/translations", request);
        }
        return call(()
                            -> ("ko".equals(request.targetLanguage())
                                            ? reader.start(key(address), actor, request.revision(),
                                                      request.idempotencyKey(), request.retryFailed())
                                            : reader.start(key(address), actor, request.revision(),
                                                      request.idempotencyKey(), request.retryFailed(),
                                                      request.targetLanguage()))
                                    .observed());
    }

    /** 원래 작업의 실패 구간만 재요청한다. 실패 상태와 소유권은 선택한 서비스가 판정한다. */
    public JsonNode repair(
            long actor, NovelReaderAddress address, String jobId, NovelReaderCommandService.RepairRequest request) {
        if (remote != null) {
            return remote.post(actor, remotePath(address) + "/translations/" + jobId + "/repair", request);
        }
        return call(()
                            -> reader
                                    .repair(key(address), actor, jobId, request.revision(), request.idempotencyKey(),
                                            request.segmentId())
                                    .observed());
    }

    /** 같은 회차의 원래 작업을 취소한다. */
    public JsonNode cancel(long actor, NovelReaderAddress address, String jobId) {
        if (remote != null) {
            return remote.post(actor, remotePath(address) + "/translations/" + jobId + "/cancel", null);
        }
        return call(() -> reader.cancel(key(address), actor, jobId).observed());
    }

    public JsonNode glossary(long actor, NovelReaderAddress address) {
        if (remote != null) {
            return remote.get(actor, remotePath(address) + "/glossary");
        }
        return call(() -> reader.glossary(key(address), actor));
    }

    /** 사용자의 회차·언어별 사전과 현재 갱신 버전을 읽는다. */
    public JsonNode glossary(long actor, NovelReaderAddress address, String targetLanguage) {
        if (remote != null) {
            return remote.get(actor, remotePath(address) + "/glossary", target(targetLanguage));
        }
        return call(() -> reader.glossary(key(address), actor, targetLanguage));
    }

    /** 공개 입력의 예상 사전 버전을 전달한다. 선택한 writer가 충돌을 판정한다. */
    public JsonNode glossary(long actor, NovelReaderAddress address, NovelReaderCommandService.GlossaryUpdate request) {
        if (remote != null) {
            return remote.post(actor, remotePath(address) + "/glossary", request);
        }
        return call(()
                            -> "ko".equals(request.targetLanguage())
                        ? reader.glossary(key(address), actor, request.expectedVersion(), request.terms())
                        : reader.glossary(key(address), actor, request.expectedVersion(), request.terms(),
                                  request.targetLanguage()));
    }

    /** 회차 낭독의 오디오와 공개 캐시 상태를 반환한다. 공급자 오류는 기존 게이트웨이 규칙으로 전파한다. */
    public JsonNode audio(long actor, NovelReaderAddress address, NovelReaderCommandService.AudioRequest request) {
        if (remote != null) {
            JsonNode result = remote.post(actor, remotePath(address) + "/audio", request);

            // 공개 플레이어가 Spring과 같은 캐시 상태로 공유 Qwen Opus의 재생 가능 여부를 판단한다.
            if (result instanceof ObjectNode audio && "qwen".equals(audio.path("provider").asText())
                    && "audio/ogg".equals(audio.path("contentType").asText())
                    && "shared-hit".equals(audio.path("cacheDisposition").asText())) {
                return audio.deepCopy().put("cacheDisposition", "HIT");
            }
            return result;
        }
        // 내장 엔진은 앞 조각의 완료를 보장할 수 없으므로 일반 경로에서 이어받을 수 있게 응답한다.
        if (request.afterSegmentId() != null) {
            throw new NovelGatewayException(409, "NOVEL_AUDIO_READ_AHEAD_UNAVAILABLE", false);
        }
        return call(()
                            -> "ko".equals(request.targetLanguage())
                        ? reader.audio(key(address), actor, request.revision(), request.segmentId(), request.language(),
                                  request.partIndex() == null ? 0 : request.partIndex())
                        : reader.audio(key(address), actor, request.revision(), request.segmentId(), request.language(),
                                  request.partIndex() == null ? 0 : request.partIndex(), request.targetLanguage()));
    }

    public JsonNode catalogStart(long actor, String platform, NovelCatalogRequest request, JsonNode source) {
        return catalogStart(actor, platform, request, () -> source);
    }

    /** 원격 writer의 경우 공개 요청만 위임한다. 내장 writer가 선택된 경우에만 원문 공급자를 호출한다. */
    JsonNode catalogStart(long actor, String platform, NovelCatalogRequest request, Supplier<JsonNode> source) {
        if (remote != null) {
            return remote.postCatalog(actor, NovelCatalogCommandService.path(platform), request);
        }

        // 기존 내장 경로의 원문 호출과 오류 순서를 유지한다.
        JsonNode raw = source.get();
        return call(() -> {
            CatalogModels.Selector selector = json.convertValue(request.selector(), CatalogModels.Selector.class);
            CatalogModels.SourcePage page = json.convertValue(raw, CatalogModels.SourcePage.class);
            return catalog.start(actor, platform, new CatalogModels.Start(selector, request.idempotencyKey(), page));
        });
    }

    /** 플랫폼에 속한 기존 카탈로그 스냅샷을 같은 actor로 조회한다. */
    public JsonNode catalogStatus(long actor, String platform, String id) {
        if (remote != null) {
            return remote.get(actor, NovelCatalogCommandService.path(platform) + "/" + NovelCatalogRequest.token(id));
        }
        NovelCatalogRequest.platform(platform);
        return call(() -> catalog.snapshot(actor, NovelCatalogRequest.token(id)));
    }

    /** 기존 카탈로그와 작품 식별자에 대해 입력의 재시도 키를 전달한다. */
    public JsonNode catalogRetry(
            long actor, String platform, String id, String item, NovelCatalogRequest.Retry request) {
        if (remote != null) {
            String path = NovelCatalogCommandService.path(platform) + "/" + NovelCatalogRequest.token(id)
                    + "/items/" + NovelCatalogRequest.token(item) + "/retry";
            return remote.post(actor, path, request);
        }
        NovelCatalogRequest.platform(platform);
        return call(()
                            -> catalog.retry(actor, NovelCatalogRequest.token(id), NovelCatalogRequest.token(item),
                                    new CatalogModels.Retry(request.idempotencyKey())));
    }

    /** 카탈로그의 기존 스냅샷을 같은 actor로 취소한다. */
    public JsonNode catalogCancel(long actor, String platform, String id) {
        if (remote != null) {
            String path = NovelCatalogCommandService.path(platform) + "/" + NovelCatalogRequest.token(id) + "/cancel";
            return remote.post(actor, path, null);
        }
        NovelCatalogRequest.platform(platform);
        return call(() -> catalog.cancel(actor, NovelCatalogRequest.token(id)));
    }

    // Go에도 Spring과 같은 별칭, 단편 회차 및 긴 문자열 ID를 전달한다.
    private String remotePath(NovelReaderAddress address) {
        EpisodeKey episode = key(address);
        return new NovelReaderAddress(episode.platform(), episode.novel(), episode.episode()).internalPath();
    }

    // 공개 파라미터의 검증은 Core가 담당하며 원격에는 고정 쿼리 이름만 보낸다.
    private Map<String, String> target(String language) {
        return Map.of("targetLanguage", NovelTargetLanguage.normalize(language));
    }

    private EpisodeKey key(NovelReaderAddress address) {
        return new EpisodeKey(address.platform(), address.novel(), address.episode());
    }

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
