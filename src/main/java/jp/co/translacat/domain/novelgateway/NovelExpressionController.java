package jp.co.translacat.domain.novelgateway;

import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.utils.ResponseUtil;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.concurrent.Semaphore;

/** 기존 리더와 같은 권한과 회차 주소로 원문 범위만 받아 조회한다. */
@RestController
public class NovelExpressionController {
    private final NovelEmbeddedService reader;
    private final NovelExpressionService expressions;
    private final Semaphore slots = new Semaphore(4);

    /** 리더의 원문 조회와 문맥 설명을 연결한다. */
    public NovelExpressionController(NovelEmbeddedService reader, NovelExpressionService expressions) {
        this.reader = reader;
        this.expressions = expressions;
    }

    /** end가 없으면 한 글자 위치에서 단어를 찾고, 있으면 지정한 반개구간을 그대로 설명한다. */
    public record Selection(String revision, String segmentId, Integer start, Integer end, String targetLanguage) {}

    /** 원문 리비전과 요청 계정을 대조한다. 조회 때문에 새 번역이나 최근 열람 기록을 만들지 않는다. */
    @PostMapping("/api/v1/{platform}/{novel}/episodes/{episode}/expression")
    public ResponseEntity<ResponseDto<NovelExpressionService.Entry>> lookup(
            @PathVariable String platform, @PathVariable String novel, @PathVariable String episode,
            @RequestBody Selection selection) {
        long actor = NovelReaderFacade.actor();
        var address = new NovelReaderAddress(platform, novel, episode);
        if (!platform.matches("(?i)syosetu|syosyetu|kakuyomu")
                || selection == null || selection.start() == null || selection.start() < 0
                || selection.segmentId() == null || selection.segmentId().length() > 128
                || selection.revision() == null || selection.revision().length() > 256
                || !("ko".equals(selection.targetLanguage()) || "en".equals(selection.targetLanguage()))) {
            throw new NovelGatewayException(400, "NOVEL_REQUEST_INVALID", false);
        }

        // 한꺼번에 많은 요청이 와도 낭독과 본문 요청의 실행 공간을 남겨 둔다.
        if (!slots.tryAcquire()) throw new NovelGatewayException(429, "NOVEL_LOOKUP_BUSY", true);
        try {
            var snapshot = reader.reader(actor, address, selection.targetLanguage());
            var entry = expressions.explain(snapshot, selection);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ResponseUtil.ok(entry));
        } finally {
            slots.release();
        }
    }
}
