package jp.co.translacat.domain.imagetranslation;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.UUID;

import static jp.co.translacat.domain.imagetranslation.ImageTranslationTypes.JobStatus;
import static jp.co.translacat.domain.imagetranslation.ImageTranslationTypes.RequestFailure;

@Component
@ConditionalOnProperty(prefix = "translacat.image-translation", name = "asset-secret")
class ImageTranslationAssets {
    private static final String JOBS = "/api/v1/image-translation/jobs";
    private static final String PREFIX = "image-translation/";
    private final Path localRoot;
    private final Path scratch;
    private final String publicOrigin;
    private final byte[] secret;
    private final String bucket;
    private final S3Client s3;
    private final ImageTranslationStore store;

    // 프로필의 공개 객체와 분리해 전용 비공개 버킷 또는 격리 파일 사본을 사용한다.
    ImageTranslationAssets(
            @Value("${translacat.image-translation.public-origin}") String publicOrigin,
            @Value("${translacat.image-translation.asset-secret}") String secret,
            @Value("${translacat.image-translation.local-root:}") String localRoot,
            @Value("${translacat.image-translation.private-bucket:}") String bucket,
            ObjectProvider<S3Client> clients, ImageTranslationStore store) throws IOException {
        this.publicOrigin = requireOrigin(publicOrigin);
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.store = store;
        if (this.secret.length < 32) {
            throw new IllegalArgumentException("Image translation asset secret requires at least 32 bytes");
        }

        // 원본은 설정된 저장소에, 임시 전송 파일은 서버의 비공개 작업 디렉터리에 둔다.
        this.bucket = bucket;
        this.s3 = bucket.isBlank() ? null : clients.getObject();
        if (s3 == null && localRoot.isBlank()) {
            throw new IllegalArgumentException("Image translation requires a private bucket or an explicit local root");
        }
        this.localRoot = localRoot.isBlank() ? null : Path.of(localRoot).toAbsolutePath().normalize();
        this.scratch = this.localRoot == null
                ? Files.createTempDirectory("translacat-image-translation-")
                : Files.createDirectories(this.localRoot.resolve(".incoming"));
    }

    // 만료 시각·객체 ID·동작을 하나의 짧은 권한으로 서명해 절대 주소를 발급한다.
    String ticket(String method, UUID job, UUID object, long deadline) {
        String action = method.equals("PUT") ? "upload" : "original";
        return publicOrigin + JOBS + "/" + job + "/files/" + object + "/" + action
                + "?expires=" + deadline + "&ticket=" + signature(method, job, object, deadline);
    }

    // 대상 동작의 서명이 일치하고 만료 전인지 입력 길이와 함께 확인한다.
    boolean permits(String method, UUID job, UUID object, long deadline, String supplied) {
        if (deadline <= Instant.now().toEpochMilli() || supplied == null || supplied.length() != 43) {
            return false;
        }
        return MessageDigest.isEqual(signature(method, job, object, deadline).getBytes(StandardCharsets.US_ASCII),
                supplied.getBytes(StandardCharsets.US_ASCII));
    }

    // 업로드 스트림의 길이를 검증해 작업이 활성인 동안만 원본으로 확정한다.
    // 기존 객체가 있으면 내용이 동일한 경우만 성공하며, 저장·전송 오류는 IOException으로 전파한다.
    void put(UUID job, UUID object, InputStream source, long expectedBytes) throws IOException {
        Path temp = Files.createTempFile(scratch, "image-", ".part");
        try {
            // 저장 전에 정확한 바이트 길이를 확인한다. 초과분은 메모리나 파일에 담지 않는다.
            try (var output = Files.newOutputStream(temp)) {
                byte[] buffer = new byte[8192];
                long remaining = expectedBytes;
                while (remaining > 0) {
                    int read = source.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (read == -1) {
                        throw new IllegalArgumentException("Unexpected upload size");
                    }
                    output.write(buffer, 0, read);
                    remaining -= read;
                }
                if (source.read() != -1) {
                    throw new IllegalArgumentException("Unexpected upload size");
                }
            }

            // 본문 전송은 잠금 밖에서 끝내고, 최종 객체 공개만 계정 삭제와 직렬화한다.
            publishWhileActive(job, object, temp);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    // 받은 임시 파일을 작업과 계정이 모두 활성일 때만 원본으로 공개한다.
    // 작업의 소유권과 상태를 잠금 아래 다시 확인하며 실제 저장 오류는 IOException으로 전달한다.
    private void publishWhileActive(UUID job, UUID object, Path incoming) throws IOException {
        try {
            store.transaction(() -> {
                // 잠금 밖에서 파일 전송이 진행되는 동안 삭제·취소가 들어올 수 있어 객체를 만들기 직전에 작업을 다시 확인한다.
                var current = store.lockWritableJob(job);
                if (current == null
                        || current.expiresAt <= ImageTranslationJobs.now()
                        || current.status == JobStatus.CANCELLED
                        || current.status == JobStatus.EXPIRED) {
                    throw new RequestFailure(HttpStatus.NOT_FOUND, "NOT_FOUND");
                }
                try {
                    publish(job, object, incoming);
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
                return null;
            });
        } catch (UncheckedIOException error) {
            throw error.getCause();
        }
    }

    // 호출자가 작업 잠금을 잡은 상태에서 검증한 임시 파일을 지정 객체로 저장한다.
    // 두 저장 방식 모두 새 객체만 생성하고, 이미 저장된 동일 내용은 재시도로 승인한다.
    private void publish(UUID job, UUID object, Path incoming) throws IOException {
        if (s3 != null) {
            putS3(job, object, incoming);
            return;
        }
        // 로컬 저장소에서는 임시 파일을 대상으로 원자적 링크를 만들어 일부만 기록된 파일이 보이지 않게 한다.
        Path target = localPath(job, object);
        Files.createDirectories(target.getParent());
        try {
            Files.createLink(target, incoming);
        } catch (FileAlreadyExistsException ignored) {
            requireMatchingCopy(job, object, incoming);
        }
    }

    // 지정한 비공개 원본의 존재 여부를 반환한다. 미존재 이외의 원격 오류는 호출자에게 전파한다.
    boolean exists(UUID job, UUID object) {
        if (s3 == null) {
            return Files.isRegularFile(localPath(job, object));
        }
        try {
            s3.headObject(request -> request.bucket(bucket).key(key(job, object)));
            return true;
        } catch (S3Exception error) {
            if (error.statusCode() == 404) {
                return false;
            }
            throw error;
        }
    }

    // 소유권과 작업 상태를 확인한 호출자가 객체를 스트리밍한다.
    InputStream open(UUID job, UUID object) throws IOException {
        if (s3 == null) {
            return Files.newInputStream(localPath(job, object));
        }
        return s3.getObject(request -> request.bucket(bucket).key(key(job, object)));
    }

    // 작업 ID의 비공개 객체만 제거하며 이미 비어 있거나 없는 작업 경로도 성공으로 처리한다.
    // 저장소 작업이 실패하면 정리 워커가 같은 작업을 재시도할 수 있도록 오류를 전파한다.
    void removeJob(UUID job) throws IOException {
        if (s3 != null) {
            String prefix = PREFIX + job + "/";
            // 접두어로 목록을 제한하고 응답 결과의 키가 같은 범위에 속하는지 다시 확인한 뒤 삭제한다.
            for (var page : s3.listObjectsV2Paginator(request -> request.bucket(bucket).prefix(prefix))) {
                for (var object : page.contents()) {
                    if (object.key().startsWith(prefix)) {
                        s3.deleteObject(request -> request.bucket(bucket).key(object.key()));
                    }
                }
            }
            return;
        }

        Path jobRoot = localRoot.resolve(job.toString()).normalize();
        if (jobRoot.getParent().equals(localRoot) && Files.isDirectory(jobRoot)) {
            try (var paths = Files.walk(jobRoot)) {
                // 작업 루트가 확인된 경우에만 자식 경로부터 지워 디렉터리 제거 순서를 맞춘다.
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    // 내용을 기준으로 해시하고 원본의 표시용 이름과 경로는 입력에 넣지 않는다.
    static String hash(byte[] value) {
        return HexFormat.of().formatHex(digest().digest(value));
    }

    // 재시도된 쓰기는 기존 객체의 전체 해시와 비교해 같은 요청만 허용한다.
    private void requireMatchingCopy(UUID job, UUID object, Path incoming) throws IOException {
        try (InputStream prior = open(job, object); InputStream replacement = Files.newInputStream(incoming)) {
            if (!MessageDigest.isEqual(digest(prior), digest(replacement))) {
                throw new IllegalArgumentException("Upload object is already sealed");
            }
        }
    }

    // 비공개 버킷에 아직 없는 객체만 업로드한다. 선행 업로드가 이미 객체를 고정했다면 두 내용이 같은지 확인한다.
    private void putS3(UUID job, UUID object, Path incoming) throws IOException {
        try {
            s3.putObject(request -> request.bucket(bucket).key(key(job, object)).ifNoneMatch("*"),
                    RequestBody.fromFile(incoming));
        } catch (S3Exception error) {
            if (error.statusCode() != 412) {
                throw error;
            }
            requireMatchingCopy(job, object, incoming);
        }
    }

    // 호출자가 연 입력 스트림의 현재 위치부터 끝까지 순차 해시해 SHA-256 바이트를 반환한다. 스트림은 호출자가 닫는다.
    private static byte[] digest(InputStream input) throws IOException {
        MessageDigest digest = digest();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            digest.update(buffer, 0, count);
        }
        return digest.digest();
    }

    // 런타임이 보장하는 SHA-256을 사용한다.
    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    // 외부 입력을 객체 경로에 직접 사용하지 않는다.
    private Path localPath(UUID job, UUID object) {
        return localRoot.resolve(job.toString()).resolve(object.toString());
    }

    private static String key(UUID job, UUID object) {
        return PREFIX + job + "/" + object;
    }

    // 요청 메서드와 작업·객체 ID 및 만료에 결합된 서명을 URL-safe 문자열로 반환한다. 서명기 구성 오류는 상태 예외로 전달한다.
    private String signature(String method, UUID job, UUID object, long deadline) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            String value = method + "/" + job + "/" + object + "/" + deadline;
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Image ticket signing is unavailable", error);
        }
    }

    // 설정값에서 서명 링크 발급에 사용할 HTTPS 또는 개발용 loopback origin만 얻는다. 잘못된 구성은 기동 전에 예외로 드러낸다.
    private static String requireOrigin(String value) {
        URI origin = URI.create(value);
        boolean https = "https".equals(origin.getScheme());
        boolean loopback = "http".equals(origin.getScheme())
                && ("127.0.0.1".equals(origin.getHost()) || "localhost".equals(origin.getHost()));
        if ((!https && !loopback)
                || origin.getHost() == null
                || origin.getRawUserInfo() != null
                || origin.getRawQuery() != null
                || origin.getRawFragment() != null
                || (!origin.getRawPath().isEmpty() && !origin.getRawPath().equals("/"))) {
            throw new IllegalArgumentException("Image translation public origin is invalid");
        }
        return origin.getScheme() + "://" + origin.getRawAuthority();
    }
}
