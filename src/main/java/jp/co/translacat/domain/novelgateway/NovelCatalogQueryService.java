package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class NovelCatalogQueryService {
    private final NovelGateway gateway;
    public JsonNode snapshot(long actor, String platform, String id) {
        return gateway.catalogStatus(actor, platform, id);
    }
}
