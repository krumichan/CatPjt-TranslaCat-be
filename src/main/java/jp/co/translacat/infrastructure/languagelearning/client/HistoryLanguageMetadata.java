package jp.co.translacat.infrastructure.languagelearning.client;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jp.co.translacat.domain.languagelearning.history.dto.response.LearningHistoryItemResponseDto;
import jp.co.translacat.domain.languagelearning.level.dto.response.LevelTestHistoryItemResponseDto;

import java.io.IOException;

/** 순차 배포 중 이전 LL의 이력에는 새 언어 메타데이터만 null로 보완한다. */
final class HistoryLanguageMetadata {
    private HistoryLanguageMetadata() {
    }

    static <T> T readValue(ObjectMapper json, byte[] bytes, Class<T> type) throws IOException {
        return readValue(json, bytes, json.constructType(type));
    }

    // 이력 JSON을 대상 타입으로 읽는다. 순차 배포 중 빠진 언어 필드만 보완하며 읽기 오류는 호출자에게 전달한다.
    static <T> T readValue(ObjectMapper json, byte[] bytes, JavaType type) throws IOException {
        // 대상 DTO의 타입을 따라 중첩 이력/레벨 summary까지 확인하며 원문 JSON에는 손대지 않는다.
        JsonNode value = json.readTree(bytes);
        supplement(json, value, type);

        // 언어 필드를 보완한 다음 기존의 엄격한 DTO 역직렬화를 적용해 다른 누락 필드는 계속 거부한다.
        return json.readValue(value.traverse(json), type);
    }

    // 이력 DTO에 해당하는 트리 노드에 빠진 언어 필드만 null로 채운다. 이미 있는 값은 유지한다.
    private static void supplement(ObjectMapper json, JsonNode value, JavaType type) {
        if (value == null || value.isNull())
            return;

        // 리스트 타입은 요소의 타입으로 재귀 처리하고, 나머지는 JSON 객체에만 필드를 보완한다.
        if (type.isContainerType() && value.isArray()) {
            value.forEach(item -> supplement(json, item, type.getContentType()));
            return;
        }
        if (!(value instanceof ObjectNode object))
            return;

        // 기존 필수 creator 속성은 그대로 엄격 검사한다. 두 이력 DTO의 새 필드만 선택적이다.
        Class<?> raw = type.getRawClass();
        if (raw == LearningHistoryItemResponseDto.class || raw == LevelTestHistoryItemResponseDto.class) {
            if (!object.has("originLanguage"))
                object.putNull("originLanguage");
            if (!object.has("learningLanguage"))
                object.putNull("learningLanguage");
        }

        // 바깥 DTO 안의 이력까지 처리할 수 있게 각 레코드 컴포넌트의 타입으로 내려간다.
        if (raw.isRecord()) {
            for (var component : raw.getRecordComponents()) {
                supplement(json, object.get(component.getName()), json.constructType(component.getGenericType()));
            }
        }
    }
}
