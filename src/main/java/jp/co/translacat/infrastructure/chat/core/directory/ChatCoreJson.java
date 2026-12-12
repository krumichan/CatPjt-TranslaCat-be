package jp.co.translacat.infrastructure.chat.core.directory;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.util.Map;

public final class ChatCoreJson {
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    private ChatCoreJson() {
    }

    /**
     * 지정된 바이트 제한 안에서 내부 요청의 JSON 객체를 한 번 읽는다.
     * @param request 읽을 본문이 들어 있는 서블릿 요청
     * @param limit 허용하는 최대 본문 바이트 수
     * @return 중복 키가 없는 JSON 객체
     * @throws IOException 비어 있거나 너무 큰 본문, 잘못된 JSON 또는 객체가 아닌 본문
     */
    public static JsonNode read(HttpServletRequest request, int limit) throws IOException {
        // 제한을 넘었는지 판별할 한 바이트까지만 읽어 파싱 전에 크기를 검증한다.
        byte[] bytes = request.getInputStream().readNBytes(limit + 1);
        if (bytes.length == 0 || bytes.length > limit)
            throw new IOException();
        // 이후 라우트가 필드 계약을 검사하므로 공통 파서는 객체 형태까지만 보장한다.
        JsonNode body = MAPPER.readTree(bytes);
        if (body == null || !body.isObject())
            throw new IOException();
        return body;
    }

    /**
     * 요청별 상세 정보 없이 일관된 내부 CHAT 오류 응답을 만든다.
     * @param status 호출자가 선택한 HTTP 상태 코드
     * @return 캐시 금지 헤더와 공통 오류 코드를 담은 응답
     */
    public static ResponseEntity<?> rejected(int status) {
        return ResponseEntity.status(status)
                .header("Cache-Control", "no-store")
                .body(Map.of("code", "CHAT_CORE_REQUEST_REJECTED"));
    }
}
