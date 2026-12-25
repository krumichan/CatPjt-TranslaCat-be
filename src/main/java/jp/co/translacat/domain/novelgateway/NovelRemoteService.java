package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jp.co.translacat.infrastructure.novel.client.NovelServiceClient;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.NovelTargetLanguage;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.function.Supplier;

/** 원격 요청은 인증된 계정으로 한 번만 보낸다. 오류가 나도 내장 저장소에 쓰지 않는다. */
@Service
@ConditionalOnProperty(prefix = "novel.gateway", name = "native-enabled", havingValue = "true")
public class NovelRemoteService implements NovelGateway {
    private final NovelServiceClient remote;

    /** 내장 리더나 원문 수집기를 생성하지 않고 전용 클라이언트만 연결한다. */
    public NovelRemoteService(NovelServiceClient remote) {
        this.remote = remote;
    }

    @Override
    public JsonNode reader(long actor, NovelReaderAddress address) {
        return remote.get(actor, remotePath(address) + "/reader");
    }

    @Override
    public JsonNode reader(long actor, NovelReaderAddress address, String targetLanguage) {
        return remote.get(actor, remotePath(address) + "/reader", target(targetLanguage));
    }

    @Override
    public JsonNode status(long actor, NovelReaderAddress address, String jobId) {
        return remote.get(actor, remotePath(address) + "/translations/" + jobId);
    }

    @Override
    public JsonNode start(long actor, NovelReaderAddress address, NovelReaderCommandService.TranslationStart request) {
        return remote.post(actor, remotePath(address) + "/translations", request);
    }

    @Override
    public JsonNode repair(
            long actor, NovelReaderAddress address, String jobId, NovelReaderCommandService.RepairRequest request) {
        return remote.post(actor, remotePath(address) + "/translations/" + jobId + "/repair", request);
    }

    @Override
    public JsonNode cancel(long actor, NovelReaderAddress address, String jobId) {
        return remote.post(actor, remotePath(address) + "/translations/" + jobId + "/cancel", null);
    }

    @Override
    public JsonNode glossary(long actor, NovelReaderAddress address) {
        return remote.get(actor, remotePath(address) + "/glossary");
    }

    @Override
    public JsonNode glossary(long actor, NovelReaderAddress address, String targetLanguage) {
        return remote.get(actor, remotePath(address) + "/glossary", target(targetLanguage));
    }

    @Override
    public JsonNode glossary(long actor, NovelReaderAddress address, NovelReaderCommandService.GlossaryUpdate request) {
        return remote.post(actor, remotePath(address) + "/glossary", request);
    }

    @Override
    public JsonNode audio(long actor, NovelReaderAddress address, NovelReaderCommandService.AudioRequest request) {
        JsonNode result = remote.post(actor, remotePath(address) + "/audio", request);

        // 공개 플레이어가 Spring과 같은 캐시 상태로 공유 Qwen Opus의 재생 가능 여부를 판단한다.
        if (result instanceof ObjectNode audio && "qwen".equals(audio.path("provider").asText())
                && "audio/ogg".equals(audio.path("contentType").asText())
                && "shared-hit".equals(audio.path("cacheDisposition").asText())) {
            return audio.deepCopy().put("cacheDisposition", "HIT");
        }
        return result;
    }

    @Override
    public JsonNode catalogStart(long actor, String platform, NovelCatalogRequest request, Supplier<JsonNode> source) {
        return remote.postCatalog(actor, NovelCatalogCommandService.path(platform), request);
    }

    @Override
    public JsonNode catalogStatus(long actor, String platform, String id) {
        return remote.get(actor, NovelCatalogCommandService.path(platform) + "/" + NovelCatalogRequest.token(id));
    }

    @Override
    public JsonNode catalogRetry(
            long actor, String platform, String id, String item, NovelCatalogRequest.Retry request) {
        String path = NovelCatalogCommandService.path(platform) + "/" + NovelCatalogRequest.token(id)
                + "/items/" + NovelCatalogRequest.token(item) + "/retry";
        return remote.post(actor, path, request);
    }

    @Override
    public JsonNode catalogCancel(long actor, String platform, String id) {
        String path = NovelCatalogCommandService.path(platform) + "/" + NovelCatalogRequest.token(id) + "/cancel";
        return remote.post(actor, path, null);
    }

    // Go에도 Spring과 같은 별칭, 단편 회차 및 긴 문자열 ID를 전달한다.
    private String remotePath(NovelReaderAddress address) {
        EpisodeKey episode = new EpisodeKey(address.platform(), address.novel(), address.episode());
        return new NovelReaderAddress(episode.platform(), episode.novel(), episode.episode()).internalPath();
    }

    // 공개 파라미터의 검증은 Core가 담당하며 원격에는 고정 쿼리 이름만 보낸다.
    private Map<String, String> target(String language) {
        return Map.of("targetLanguage", NovelTargetLanguage.normalize(language));
    }

}
