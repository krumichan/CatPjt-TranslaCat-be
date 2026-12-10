package jp.co.translacat.infrastructure.storage.s3;

import jp.co.translacat.domain.user.profile.storage.model.ImageStorageUpload;
import jp.co.translacat.domain.user.profile.storage.port.ImageStoragePort;
import jp.co.translacat.novel.application.NovelAudioObjectStore;
import jp.co.translacat.novel.domain.NovelProblem;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.infrastructure.storage.config.StorageProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

@Component
@ConditionalOnProperty(prefix = "translacat.storage", name = "type", havingValue = "s3")
public class S3CompatibleImageStorageAdapter implements ImageStoragePort, NovelAudioObjectStore {
    private final S3Client s3Client;
    private final String bucket;
    private final String publicBaseUrl;

    public S3CompatibleImageStorageAdapter(S3Client s3Client, StorageProperties properties) {
        this.s3Client = s3Client;
        this.bucket = properties.getS3().getBucket();
        this.publicBaseUrl = stripTrailingSlash(properties.getS3().getPublicBaseUrl());
    }

    /** 이미지 바이트를 공개 캐시 정책과 지정 MIME으로 업로드한다. SDK가 실패하면 업무 예외로 전달한다. */
    @Override
    public void store(ImageStorageUpload upload) {
        PutObjectRequest request = PutObjectRequest.builder()
                                           .bucket(bucket)
                                           .key(upload.objectKey())
                                           .contentType(upload.contentType())
                                           .cacheControl("public, max-age=31536000, immutable")
                                           .overrideConfiguration(config
                                                   -> config.apiCallTimeout(java.time.Duration.ofSeconds(30))
                                                           .apiCallAttemptTimeout(java.time.Duration.ofSeconds(15)))
                                           .build();

        // 요청에 객체 키·캐시·호출 제한을 지정한 뒤 실제 이미지 바이트를 전송한다.
        try {
            s3Client.putObject(request, RequestBody.fromBytes(upload.bytes()));
        } catch (SdkException e) {
            throw new BusinessException("이미지 저장소 업로드에 실패했습니다.", e);
        }
    }

    /** 설정 버킷의 지정 객체를 제한 시간 안에서 삭제한다. SDK 오류는 이미지 삭제 업무 오류로 전달한다. */
    @Override
    public void delete(String objectKey) {
        DeleteObjectRequest request = DeleteObjectRequest.builder()
                                              .bucket(bucket)
                                              .key(objectKey)
                                              .overrideConfiguration(config
                                                      -> config.apiCallTimeout(java.time.Duration.ofSeconds(5))
                                                              .apiCallAttemptTimeout(java.time.Duration.ofSeconds(3)))
                                              .build();

        try {
            s3Client.deleteObject(request);
        } catch (SdkException e) {
            throw new BusinessException("이미지 저장소 삭제에 실패했습니다.", e);
        }
    }

    @Override
    public String resolvePublicUrl(String objectKey) {
        return publicBaseUrl + "/" + objectKey;
    }

    @Override
    public boolean supportsAccountDeletion() {
        return true;
    }

    /** 양의 계정 ID로 제한한 버킷 접두사의 객체를 최대 100개 처리한다. 잔여 객체가 없을 때 true다. */
    @Override
    public boolean deleteUserProfileObjects(long userId) {
        if (userId <= 0)
            throw new IllegalArgumentException("Positive account ID required");
        String prefix = "user-profile/" + userId + "/";
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        try {
            var listed = s3Client.listObjectsV2(ListObjectsV2Request.builder()
                            .bucket(bucket)
                            .prefix(prefix)
                            .maxKeys(100)
                            .overrideConfiguration(config
                                    -> config.apiCallTimeout(java.time.Duration.ofSeconds(5))
                                            .apiCallAttemptTimeout(java.time.Duration.ofSeconds(3)))
                            .build());
            for (var object : listed.contents()) {
                // 운영 설정의 bucket과 정확한 숫자 계정 prefix만 사용한다. 객체 key를 다른 계정으로 확장하지 않는다.
                if (!object.key().startsWith(prefix))
                    throw new IllegalStateException("Profile cleanup object escaped prefix");
                if (System.nanoTime() >= deadline)
                    return false;
                s3Client.deleteObject(DeleteObjectRequest.builder()
                                .bucket(bucket)
                                .key(object.key())
                                .overrideConfiguration(config
                                        -> config.apiCallTimeout(java.time.Duration.ofSeconds(5))
                                                .apiCallAttemptTimeout(java.time.Duration.ofSeconds(3)))
                                .build());
            }

            // 삭제 후 접두사를 한 건만 더 조회해 다음 배치가 필요한지 판단한다.
            var remaining = s3Client.listObjectsV2(ListObjectsV2Request.builder()
                            .bucket(bucket)
                            .prefix(prefix)
                            .maxKeys(1)
                            .overrideConfiguration(config
                                    -> config.apiCallTimeout(java.time.Duration.ofSeconds(5))
                                            .apiCallAttemptTimeout(java.time.Duration.ofSeconds(3)))
                            .build());
            return remaining.contents().isEmpty();
        } catch (SdkException failure) {
            throw new BusinessException("프로필 이미지 정리에 실패했습니다.", "PROFILE_CLEANUP_UNAVAILABLE");
        }
    }

    @Override
    public void put(String objectKey, Path file, String contentType, long bytes, String sha256) {
        putAndGetEtag(objectKey, file, contentType, bytes, sha256);
    }

    /** 음성 키에 파일·타입·해시 메타데이터를 저장하고 SDK가 반환한 ETag를 전달한다. 저장 취소·실패는 공통 저장소 오류다. */
    @Override
    public String putAndGetEtag(String objectKey, Path file, String contentType, long bytes, String sha256) {
        // 전송 전에 음성 객체용 키를 검사하고 해시 메타데이터로 이후 조회에서 동일 바이트를 대조할 수 있게 한다.
        requireAudioKey(objectKey);
        try {
            // 기존 이미지 R2 bucket을 공유한다. 재생 응답은 BE가 전달하며 bucket 자체는 공개 접근 가능하다.
            return s3Client.putObject(PutObjectRequest.builder()
                                       .bucket(bucket)
                                       .key(objectKey)
                                       .contentType(contentType)
                                       .overrideConfiguration(config
                                               -> config.apiCallTimeout(java.time.Duration.ofSeconds(30))
                                                       .apiCallAttemptTimeout(java.time.Duration.ofSeconds(15)))
                                       .contentLength(bytes)
                                       .cacheControl("private, max-age=31536000, immutable")
                                       .metadata(Map.of("sha256", sha256))
                                       .build(),
                    RequestBody.fromFile(file)).eTag();
        } catch (SdkException failure) {
            throw unavailable();
        }
    }

    /** 음성 객체의 크기·해시·미디어 메타데이터를 반환한다. 저장소 404와 나머지 연결 오류를 구분한다. */
    @Override
    public ObjectInfo head(String objectKey) {
        requireAudioKey(objectKey);
        try {
            var response = s3Client.headObject(HeadObjectRequest.builder().bucket(bucket).key(objectKey).build());
            return new ObjectInfo(response.contentLength(), response.metadata().get("sha256"), response.contentType());
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404)
                throw new NovelAudioObjectStore.Missing();
            throw unavailable();
        } catch (SdkException failure) {
            throw unavailable();
        }
    }

    @Override
    public void deleteAudio(String objectKey) {
        requireAudioKey(objectKey);
        delete(objectKey);
    }

    /** 음성 객체의 본문과 원격 MIME 타입을 최대 지정 크기까지 읽는다. 객체 누락과 크기 초과 및 저장소 장애를 구분한다. */
    @Override
    public ObjectData read(String objectKey, int maxBytes) {
        requireAudioKey(objectKey);
        try (var stream = s3Client.getObject(GetObjectRequest.builder().bucket(bucket).key(objectKey).build())) {
            // 크기 초과를 판단할 만큼만 읽고 스트림은 성공과 실패 모두에서 닫힌다.
            byte[] data = stream.readNBytes(maxBytes + 1);
            if (data.length > maxBytes)
                throw new NovelProblem("AUDIO_OBJECT_TOO_LARGE", 502);
            return new ObjectData(data, stream.response().contentType());
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404)
                throw new NovelAudioObjectStore.Missing();
            throw unavailable();
        } catch (IOException | SdkException failure) {
            throw unavailable();
        }
    }

    private static void requireAudioKey(String key) {
        if (key == null || !key.matches("novel/audio/v1/[0-9a-f]{64}/[0-9]+\\.(?:wav|ogg)")) {
            throw new NovelProblem("AUDIO_OBJECT_KEY_INVALID", 400);
        }
    }

    private static NovelProblem unavailable() {
        return new NovelProblem("AUDIO_STORAGE_UNAVAILABLE", 503, true, 1000);
    }

    private String stripTrailingSlash(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("STORAGE_S3_PUBLIC_BASE_URL 설정이 필요합니다.");
        }

        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}
