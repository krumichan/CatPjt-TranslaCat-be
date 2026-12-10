package jp.co.translacat.global.utils;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class JsonParser {
    private final ObjectMapper objectMapper;

    public String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            log.error("JSON conversion failed", e);
            throw new RuntimeException("JSON 변환 실패", e);
        }
    }

    /** 지정 원소 타입에 맞게 JSON 배열을 역직렬화한다. 변환 실패는 원인 예외를 담은 RuntimeException으로 전달한다. */
    @SneakyThrows
    public <T> List<T> parseToList(String raw, Class<T> clazz) {
        // TODO: 로그 남길지 말지 결정 필요.
        //        log.info("JsonParser - class: {}, parse target: {}", clazz.getName(), raw);
        // 리스트의 원소 타입을 Jackson에 전달해 역직렬화 결과가 맵으로 떨어지지 않게 한다.
        try {
            return objectMapper.readValue(
                    raw, objectMapper.getTypeFactory().constructCollectionType(List.class, clazz));
        } catch (JsonProcessingException e) {
            log.error("JSON conversion failed", e);
            throw new RuntimeException("JSON conversion failed", e);
        }
    }

    public Object parseToObject(String json) {
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (JsonProcessingException e) {
            log.error("JSON to Object parsing failed", e);
            throw new RuntimeException("JSON to Object parsing failed", e);
        }
    }
}
