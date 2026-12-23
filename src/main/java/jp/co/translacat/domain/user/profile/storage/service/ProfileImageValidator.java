package jp.co.translacat.domain.user.profile.storage.service;

import jp.co.translacat.domain.user.profile.storage.model.ProfileImageType;
import jp.co.translacat.domain.user.profile.storage.model.ProfileImageUploadFile;
import jp.co.translacat.domain.user.profile.storage.model.ValidatedImage;
import jp.co.translacat.global.exception.BusinessException;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;

@Component
public class ProfileImageValidator {
    private static final Set<String> ALLOWED_DECLARED_CONTENT_TYPES =
            Set.of("image/jpeg", "image/png", "image/webp", "application/octet-stream");

    /**
     * 이미지 종류별 용량과 지원되는 파일 시그니처, 선언한 Content-Type의 일치 여부를 확인한다.
     * @param file 원본 파일의 바이트와 클라이언트가 선언한 형식
     * @param imageType 파일 제한과 저장 위치를 결정할 프로필 이미지 종류
     * @return 감지한 형식과 확장자, 원본 파일 바이트
     * @throws BusinessException 파일이 없거나 용량·형식 검사에 실패한 경우
     */
    public ValidatedImage validate(ProfileImageUploadFile file, ProfileImageType imageType) {
        if (file == null || file.bytes() == null || file.bytes().length == 0) {
            throw new BusinessException("이미지 파일은 필수입니다.", "PROFILE_IMAGE_FILE_REQUIRED");
        }

        if (file.bytes().length > imageType.getMaxBytes()) {
            throw new BusinessException("이미지 파일 용량이 허용 범위를 초과했습니다.", "PROFILE_IMAGE_FILE_TOO_LARGE");
        }

        // 빈 파일과 초과 파일을 먼저 가려낸 뒤 실제 바이트 형식을 기준으로 선언 값을 검사한다.
        DetectedImageFormat detectedFormat = detect(file.bytes());
        validateDeclaredContentType(file.contentType(), detectedFormat);

        return new ValidatedImage(detectedFormat.contentType(), detectedFormat.extension(), file.bytes());
    }

    // 선언한 MIME 유형이 있으면 감지 결과와 비교한다. 범용 바이너리 MIME에는 일치 비교를 생략한다.
    private void validateDeclaredContentType(String declaredContentType, DetectedImageFormat detectedFormat) {
        if (declaredContentType == null || declaredContentType.isBlank()) {
            return;
        }

        String normalized = declaredContentType.toLowerCase(Locale.ROOT).split(";")[0].trim();

        if (!ALLOWED_DECLARED_CONTENT_TYPES.contains(normalized)) {
            throw new BusinessException("지원하지 않는 이미지 형식입니다. JPEG, PNG, WEBP만 사용할 수 있습니다.",
                    "PROFILE_IMAGE_UNSUPPORTED_CONTENT_TYPE");
        }

        // 지원 목록 확인 뒤 구체적인 이미지 유형의 이름만 감지 결과와 일치하도록 요구한다.
        if (!"application/octet-stream".equals(normalized) && !detectedFormat.contentType().equals(normalized)) {
            throw new BusinessException("파일의 Content-Type과 실제 이미지 형식이 일치하지 않습니다.",
                    "PROFILE_IMAGE_CONTENT_TYPE_MISMATCH");
        }
    }

    // 지원하는 JPEG·PNG·WebP 헤더 시그니처를 먼저 찾고 일치하지 않는 바이트는 이미지 입력 오류로 처리한다.
    private DetectedImageFormat detect(byte[] bytes) {
        if (isJpeg(bytes)) {
            return new DetectedImageFormat("image/jpeg", "jpg");
        }

        if (isPng(bytes)) {
            return new DetectedImageFormat("image/png", "png");
        }

        if (isWebp(bytes)) {
            return new DetectedImageFormat("image/webp", "webp");
        }

        throw new BusinessException("지원하지 않거나 손상된 이미지 파일입니다. JPEG, PNG, WEBP만 사용할 수 있습니다.",
                "PROFILE_IMAGE_INVALID_BINARY");
    }

    private boolean isJpeg(byte[] bytes) {
        return bytes.length >= 3 && unsigned(bytes[0]) == 0xFF && unsigned(bytes[1]) == 0xD8
                && unsigned(bytes[2]) == 0xFF;
    }

    // 입력 길이를 먼저 확인하고 PNG의 고정 8바이트 시그니처가 일치하는지 반환한다.
    private boolean isPng(byte[] bytes) {
        int[] signature = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};

        if (bytes.length < signature.length) {
            return false;
        }

        for (int i = 0; i < signature.length; i++) {
            if (unsigned(bytes[i]) != signature[i]) {
                return false;
            }
        }

        return true;
    }

    private boolean isWebp(byte[] bytes) {
        return bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P';
    }

    private int unsigned(byte value) {
        return Byte.toUnsignedInt(value);
    }

    private record DetectedImageFormat(String contentType, String extension) {}
}
