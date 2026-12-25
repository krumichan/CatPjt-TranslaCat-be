package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.utils.ResponseUtil;
import jp.co.translacat.infrastructure.novel.client.NovelServiceClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 기존 리더와 같은 관리자 권한으로 소설 서비스의 음성 목록을 제공한다. */
@RestController
@ConditionalOnProperty(prefix = "novel.gateway", name = "native-enabled", havingValue = "true")
public class NovelVoiceController {
    private final NovelServiceClient client;

    /** 음성 정책을 캐시하지 않고 선택된 원격 서비스에 위임한다. */
    public NovelVoiceController(NovelServiceClient client) {
        this.client = client;
    }

    /** 저장된 설정을 복원할 때 쓸 별칭과 실제 허용 언어 목록을 반환한다. */
    @GetMapping("/api/v1/novel/voices")
    public ResponseDto<JsonNode> voices() {
        return ResponseUtil.ok(client.get(NovelReaderFacade.actor(), "/internal/v1/novel/voices"));
    }
}
