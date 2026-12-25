package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.utils.ResponseUtil;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import jp.co.translacat.infrastructure.novel.client.NovelServiceClient;
import jp.co.translacat.novel.domain.EpisodeKey;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 내장 음성 서비스 없이 관리자 권한과 기존 도구의 응답 형태를 유지한다. */
@RestController
@ConditionalOnProperty(prefix = "novel.gateway", name = "native-enabled", havingValue = "true")
@RequestMapping("/api/v1/admin/novel/audio-preparation/{platform}/{novel}")
@PreAuthorize("hasRole('ADMIN')")
public class NovelRemotePreparationController {
    private static final String PREFIX = "/internal/v1/novel/";
    private final NovelServiceClient client;

    /** 관리자의 세션 대신 위임 JWT를 발급하는 클라이언트만 사용한다. */
    public NovelRemotePreparationController(NovelServiceClient client) {
        this.client = client;
    }

    /** 회차 ID는 정수로 변환하지 않고 단편은 short 하나로 돌려준다. */
    public record Episodes(List<String> ids, Integer nextPage) {}

    /** 원문 목차를 조회해 회차만 추린다. 번역과 낭독 작업을 시작하지 않는다. */
    @GetMapping
    public ResponseDto<Episodes> episodes(@PathVariable String platform, @PathVariable String novel,
            @RequestParam(defaultValue = "1") int page) {
        long actor = NovelReaderFacade.actor();
        String site = EpisodeKey.normalizePlatform(platform);
        boolean kakuyomu = "kakuyomu".equals(site);
        EpisodeKey key = new EpisodeKey(site, novel, kakuyomu ? "1" : "short");
        if (page < 1 || page > 10_000) {
            throw new NovelGatewayException(400, "NOVEL_REQUEST_INVALID", false);
        }

        // 내장 도구와 같은 언어·페이지로 원문만 요청한다.
        JsonNode index = client.get(actor, PREFIX + site + "/novels/" + key.novel(),
                Map.of("page", Integer.toString(page), "targetLanguage", "en"));
        if (!kakuyomu && index.path("isShortStory").asBoolean()) {
            return ResponseUtil.ok(new Episodes(List.of("short"), null));
        }

        // 잘못된 목록을 빈 회차 목록으로 확정하지 않는다.
        JsonNode next = index.path("pageInfo").path("nextPage");
        if (!index.path("episodes").isArray() || (!next.isNull() && !next.isMissingNode() && !next.isInt())) {
            throw new NovelGatewayException(502, "NOVEL_RESPONSE_INVALID", false);
        }
        List<String> ids = new ArrayList<>();
        for (JsonNode item : index.path("episodes")) {
            String id = item.path("identifier").asText("");
            if (id.isBlank()) {
                throw new NovelGatewayException(502, "NOVEL_RESPONSE_INVALID", false);
            }
            ids.add(id);
        }
        return ResponseUtil.ok(new Episodes(ids, next.isInt() ? next.intValue() : null));
    }

    /** 생략한 형식은 원격 서비스의 기존 WAV 기본값에 맡긴다. */
    @GetMapping("/{episode}")
    public ResponseDto<JsonNode> plan(@PathVariable String platform, @PathVariable String novel,
            @PathVariable String episode, @RequestParam String voice, @RequestParam(required = false) String contentType) {
        long actor = NovelReaderFacade.actor();
        var query = contentType == null ? Map.of("voice", voice) : Map.of("voice", voice, "contentType", contentType);
        return ResponseUtil.ok(client.get(actor, path(platform, novel, episode), query));
    }

    /** 원격 서비스가 크기·형식·버전을 검사해 저장한다. 전송 실패 시 재시도하지 않는다. */
    @PutMapping("/{episode}")
    public ResponseDto<JsonNode> upload(@PathVariable String platform, @PathVariable String novel,
            @PathVariable String episode, @RequestBody JsonNode upload) {
        long actor = NovelReaderFacade.actor();
        return ResponseUtil.ok(client.putPreparedAudio(actor, path(platform, novel, episode), upload));
    }

    /** 모든 단위의 저장 검증을 통과한 버전만 원격에서 발행한다. */
    @PutMapping("/{episode}/publication")
    public ResponseDto<Boolean> publish(@PathVariable String platform, @PathVariable String novel,
            @PathVariable String episode, @RequestParam String revision, @RequestParam String voice) {
        long actor = NovelReaderFacade.actor();
        client.publishPreparedAudio(actor, path(platform, novel, episode) + "/publication",
                Map.of("revision", revision, "voice", voice));
        return ResponseUtil.ok(true);
    }

    // 임의 URL이 들어가지 않도록 기존 식별자 검증과 별칭 정규화를 먼저 적용한다.
    private static String path(String platform, String novel, String episode) {
        EpisodeKey key = new EpisodeKey(platform, novel, episode);
        return PREFIX + "admin/novel/audio-preparation/" + key.platform() + "/" + key.novel() + "/" + key.episode();
    }
}
