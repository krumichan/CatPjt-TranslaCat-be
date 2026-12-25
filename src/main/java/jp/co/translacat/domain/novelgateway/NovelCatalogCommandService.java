package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.infrastructure.novel.client.NovelCatalogSourceAdapter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class NovelCatalogCommandService {
    private final NovelGateway gateway;
    private final ObjectProvider<NovelCatalogSourceAdapter> source;

    /** 플랫폼을 먼저 검증하고 선택한 카탈로그 writer로 최초 요청을 보낸다. */
    public JsonNode start(long actor, String platform, NovelCatalogRequest request) {
        NovelCatalogRequest.platform(platform);
        // 내장 writer만 Core의 원문 adapter를 사용한다. Go는 자신의 원문 포트를 사용한다.
        return gateway.catalogStart(actor, platform, request, () -> source.getObject().fetch(platform, request));
    }
    public JsonNode retry(long actor, String platform, String id, String item, NovelCatalogRequest.Retry request) {
        return gateway.catalogRetry(actor, platform, id, item, request);
    }
    public JsonNode cancel(long actor, String platform, String id) {
        return gateway.catalogCancel(actor, platform, id);
    }
    static String path(String platform) {
        return "/internal/v1/novel/catalog/" + NovelCatalogRequest.platform(platform) + "/snapshots";
    }
}
