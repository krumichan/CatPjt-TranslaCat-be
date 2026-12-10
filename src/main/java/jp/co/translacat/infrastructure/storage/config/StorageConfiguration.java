package jp.co.translacat.infrastructure.storage.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;

@Configuration
@EnableConfigurationProperties(StorageProperties.class)
public class StorageConfiguration {
    /** S3 모드에서 지정한 endpoint·region·자격으로 SDK 클라이언트를 만들고 종료 시 닫는다. 필수 설정이 빠지면 생성 단계에서 실패한다. */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "translacat.storage", name = "type", havingValue = "s3")
    public S3Client s3Client(StorageProperties properties) {
        StorageProperties.S3 s3 = properties.getS3();

        requireText(s3.getEndpoint(), "STORAGE_S3_ENDPOINT");
        requireText(s3.getRegion(), "STORAGE_S3_REGION");
        requireText(s3.getBucket(), "STORAGE_S3_BUCKET");
        requireText(s3.getAccessKey(), "STORAGE_S3_ACCESS_KEY");
        requireText(s3.getSecretKey(), "STORAGE_S3_SECRET_KEY");
        requireText(s3.getPublicBaseUrl(), "STORAGE_S3_PUBLIC_BASE_URL");

        // 필수 값을 검증한 후에만 SDK 자격과 S3 호환 옵션을 만든다.
        AwsBasicCredentials credentials = AwsBasicCredentials.create(s3.getAccessKey(), s3.getSecretKey());

        S3Configuration serviceConfiguration =
                S3Configuration.builder().pathStyleAccessEnabled(true).chunkedEncodingEnabled(false).build();

        return S3Client.builder()
                .endpointOverride(URI.create(s3.getEndpoint()))
                .credentialsProvider(StaticCredentialsProvider.create(credentials))
                .region(Region.of(s3.getRegion()))
                .serviceConfiguration(serviceConfiguration)
                // 타임아웃 attempt 뒤의 숨은 PUT이 삭제 이후 같은 객체를 되살리지 않게 외부 재시도는 영속 작업이 소유한다.
                .overrideConfiguration(
                        config -> config.retryPolicy(software.amazon.awssdk.core.retry.RetryPolicy.none()))
                .build();
    }

    /** S3 모드에서 같은 endpoint·region의 객체 요청을 사전 서명하는 Bean을 등록한다. 필수 설정이 없으면 초기화가 실패한다. */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "translacat.storage", name = "type", havingValue = "s3")
    public S3Presigner s3Presigner(StorageProperties properties) {
        StorageProperties.S3 s3 = properties.getS3();

        requireText(s3.getEndpoint(), "STORAGE_S3_ENDPOINT");
        requireText(s3.getRegion(), "STORAGE_S3_REGION");
        requireText(s3.getBucket(), "STORAGE_S3_BUCKET");
        requireText(s3.getAccessKey(), "STORAGE_S3_ACCESS_KEY");
        requireText(s3.getSecretKey(), "STORAGE_S3_SECRET_KEY");

        // 필수 설정 검사 뒤 클라이언트의 경로 스타일과 동일한 서명 설정을 사용한다.
        AwsBasicCredentials credentials = AwsBasicCredentials.create(s3.getAccessKey(), s3.getSecretKey());
        S3Configuration serviceConfiguration =
                S3Configuration.builder().pathStyleAccessEnabled(true).chunkedEncodingEnabled(false).build();

        return S3Presigner.builder()
                .endpointOverride(URI.create(s3.getEndpoint()))
                .credentialsProvider(StaticCredentialsProvider.create(credentials))
                .region(Region.of(s3.getRegion()))
                .serviceConfiguration(serviceConfiguration)
                .build();
    }

    private void requireText(String value, String environmentName) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(environmentName + " 설정이 필요합니다.");
        }
    }
}
