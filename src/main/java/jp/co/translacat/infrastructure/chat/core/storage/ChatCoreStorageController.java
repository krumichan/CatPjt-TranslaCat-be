package jp.co.translacat.infrastructure.chat.core.storage;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jp.co.translacat.domain.user.profile.storage.model.ImageStorageUpload;
import jp.co.translacat.domain.user.profile.storage.model.ProfileImageType;
import jp.co.translacat.domain.user.profile.storage.model.ProfileImageUploadFile;
import jp.co.translacat.domain.user.profile.storage.model.ValidatedImage;
import jp.co.translacat.domain.user.profile.storage.port.ImageStoragePort;
import jp.co.translacat.domain.user.profile.storage.service.ProfileImageValidator;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.infrastructure.chat.core.ChatCoreServicePrincipal;
import jp.co.translacat.infrastructure.chat.core.directory.ChatCoreJson;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

@RestController
public class ChatCoreStorageController {
    private static final int MAXIMUM_BYTES = 10 * 1024 * 1024;
    private static final Pattern GENERATED_KEY = Pattern.compile(
            "(?:open-chat-profiles/[1-9][0-9]{0,18}/|chat-ai/[1-9][0-9]{0,18}/(?:profile|background)/)[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\\.(?:jpg|png|webp)");
    private final ImageStoragePort storage;
    private final ProfileImageValidator validator;

    public ChatCoreStorageController(ImageStoragePort storage, ProfileImageValidator validator) {
        this.storage = storage;
        this.validator = validator;
    }

    /**
     * CHAT 이미지 키의 공개 URL을 저장소 정책에 따라 해석한다.
     * @param caller 이미지 URL 조회 권한을 보유한 내부 서비스 주체
     * @param request 키 배열을 담은 JSON 요청
     * @return 요청에서 처음 등장한 키 순서의 URL 목록, 또는 입력·권한 오류
     */
    @PostMapping(value = "/internal/v1/chat/storage/urls", consumes = "application/json", produces = "application/json")
    public ResponseEntity<?> urls(
            @AuthenticationPrincipal ChatCoreServicePrincipal caller, HttpServletRequest request) {
        if (caller == null || !"chat:storage:read".equals(caller.scope()))
            return ChatCoreJson.rejected(403);
        // 모든 키를 검증하고 순서를 보존해 중복을 제거한 뒤에만 URL 해석을 시작한다.
        Set<String> keys = new LinkedHashSet<>();
        try {
            JsonNode body = ChatCoreJson.read(request, 64 * 1024);
            if (body.size() != 1 || !body.path("objectKeys").isArray() || body.path("objectKeys").size() < 1
                    || body.path("objectKeys").size() > 100)
                throw new IOException();
            for (JsonNode value : body.path("objectKeys")) {
                if (!value.isTextual() || !safeKey(value.textValue()))
                    throw new IOException();
                keys.add(value.textValue());
            }
        } catch (IOException ignored) {
            return ChatCoreJson.rejected(400);
        }

        // 일반 사용자 image namespace는 이 서비스 권한에 포함하지 않는다. URL 정책은 공통 storage가 소유한다.
        List<ObjectUrl> urls = keys.stream().map(key -> new ObjectUrl(key, storage.resolvePublicUrl(key))).toList();
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(Map.of("objects", urls));
    }

    /**
     * 검증된 CHAT 이미지 바이트를 요청의 새 객체 키로 저장한다.
     * @param caller 이미지 쓰기 권한을 보유한 내부 서비스 주체
     * @param request 객체 키 헤더와 이미지 본문을 담은 요청
     * @return 저장 완료 시 204, 또는 입력·권한 오류. 저장소 예외는 상위 오류 처리로 전파된다.
     */
    @PutMapping("/internal/v1/chat/storage/objects")
    public ResponseEntity<?> store(
            @AuthenticationPrincipal ChatCoreServicePrincipal caller, HttpServletRequest request) {
        if (caller == null || !"chat:storage:write".equals(caller.scope()))
            return ChatCoreJson.rejected(403);
        // 이미지 본문을 읽기 전에 요청 키가 CHAT에서 발급하는 형식인지 확인한다.
        List<String> keys = Collections.list(request.getHeaders("X-Chat-Object-Key"));
        if (keys.size() != 1 || !GENERATED_KEY.matcher(keys.getFirst()).matches())
            return ChatCoreJson.rejected(400);

        // CHAT이 생성한 새 key와 제한된 이미지 byte만 받는다. 외부 URL 다운로드나 overwrite 재시도는 하지 않는다.
        ValidatedImage image;
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAXIMUM_BYTES + 1);
            image = validator.validate(
                    new ProfileImageUploadFile(null, request.getContentType(), bytes), ProfileImageType.BACKGROUND);
            if (!keys.getFirst().endsWith("." + image.extension()))
                return ChatCoreJson.rejected(400);
        } catch (IOException | BusinessException ignored) {
            return ChatCoreJson.rejected(400);
        }

        // 유효한 입력의 storage 실패를 입력 오류로 바꾸지 않는다. 호출자는 결과 불명 상태를 보존한다.
        storage.store(new ImageStorageUpload(keys.getFirst(), image.contentType(), image.bytes()));
        return ResponseEntity.noContent().header("Cache-Control", "no-store").build();
    }

    /**
     * CHAT 서비스가 지정한 객체를 저장소에서 삭제한다.
     * @param caller 이미지 삭제 권한을 보유한 내부 서비스 주체
     * @param request 삭제할 객체 키 한 개를 담은 JSON 요청
     * @return 삭제 요청 완료 시 204, 또는 입력·권한 오류. 정리 시점은 호출자가 결정한다.
     */
    @DeleteMapping(value = "/internal/v1/chat/storage/objects", consumes = "application/json")
    public ResponseEntity<?> delete(
            @AuthenticationPrincipal ChatCoreServicePrincipal caller, HttpServletRequest request) {
        if (caller == null || !"chat:storage:delete".equals(caller.scope()))
            return ChatCoreJson.rejected(403);
        try {
            JsonNode body = ChatCoreJson.read(request, 2048);
            if (body.size() != 1
                    || !body.path("objectKey").isTextual()
                    || !safeKey(body.path("objectKey").textValue()))
                throw new IOException();

            // 삭제 시점은 CHAT의 rollback/commit 경계가 결정한다. Core는 지정된 CHAT object만 삭제한다.
            storage.delete(body.path("objectKey").textValue());
            return ResponseEntity.noContent().header("Cache-Control", "no-store").build();
        } catch (IOException ignored) {
            return ChatCoreJson.rejected(400);
        }
    }

    /**
     * 읽기와 삭제에 쓰는 키가 CHAT 저장 영역과 경로 구성 규칙을 만족하는지 확인한다.
     * @param key 검증할 저장소 객체 키
     * @return 허용되는 CHAT 객체 경로인지 여부. 객체 존재 여부는 조회하지 않는다.
     */
    public static boolean safeKey(String key) {
        if (key == null || key.length() > 500 || !(key.startsWith("open-chat-profiles/") || key.startsWith("chat-ai/"))
                || key.indexOf('\\') >= 0 || key.indexOf('%') >= 0 || key.chars().anyMatch(Character::isISOControl))
            return false;

        // 주소의 기본 형식을 확인한 뒤 빈 경로 구성 요소와 상대 경로 표기를 걸러낸다.
        return Arrays.stream(key.split("/", -1))
                .noneMatch(part -> part.isBlank() || part.equals(".") || part.equals(".."));
    }

    public record ObjectUrl(String objectKey, String url) {}
}
