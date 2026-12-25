package itmo.is1.storage;

import itmo.is1.service.ApiException;
import itmo.is1.service.ImportTrace;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URI;
import java.time.Duration;
import java.util.logging.Logger;

@ApplicationScoped
public class ImportFileStorage {
    private static final Logger LOG = Logger.getLogger(ImportFileStorage.class.getName());

    private S3Client s3;
    private String bucket;

    @PostConstruct
    void start() {
        bucket = System.getenv().getOrDefault("IS1_S3_BUCKET", "is1-imports");
        String endpoint = System.getenv("IS1_S3_ENDPOINT");
        var client = S3Client.builder()
                .region(Region.of(System.getenv().getOrDefault("AWS_REGION", "us-east-1")))
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(2)).socketTimeout(Duration.ofSeconds(5)))
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(10)));
        if (endpoint != null && !endpoint.isBlank()) {
            client.endpointOverride(URI.create(endpoint)).forcePathStyle(true)
                    .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                    .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
        }
        s3 = client.build();
        LOG.info(() -> "S3 | Клиент настроен | бакет=" + bucket + " | регион=" + s3.serviceClientConfiguration().region());
    }

    @PreDestroy
    void stop() {
        s3.close();
    }

    public void prepare(ImportTrace trace, byte[] content) {
        try {
            s3.putObject(request -> request.bucket(bucket).key(trace.key()).contentType("application/octet-stream")
                            .tagging("import-state=PREPARED"),
                    RequestBody.fromBytes(content));
            LOG.info(() -> "S3 | Файл сохранён | бакет=" + bucket + trace.fields() + " | байт=" + content.length);
        } catch (RuntimeException e) {
            throw unavailable("сохранить", trace, e);
        }
    }

    public void commit(ImportTrace trace) {
        try {
            s3.putObjectTagging(request -> request.bucket(bucket).key(trace.key())
                    .tagging(tags -> tags.tagSet(software.amazon.awssdk.services.s3.model.Tag.builder()
                            .key("import-state").value("COMMITTED").build())));
            LOG.info(() -> "S3 | Фаза COMMIT подтверждена | бакет=" + bucket + trace.fields());
        } catch (RuntimeException e) {
            throw unavailable("зафиксировать", trace, e);
        }
    }

    public void delete(ImportTrace trace) {
        try {
            s3.deleteObject(request -> request.bucket(bucket).key(trace.key()));
            LOG.info(() -> "S3 | Очистка после отката завершена | бакет=" + bucket + trace.fields());
        } catch (RuntimeException e) {
            throw unavailable("удалить", trace, e);
        }
    }

    public byte[] read(ImportTrace trace) {
        try {
            byte[] content = s3.getObjectAsBytes(request -> request.bucket(bucket).key(trace.key())).asByteArray();
            LOG.info(() -> "S3 | Файл прочитан | бакет=" + bucket + trace.fields() + " | байт=" + content.length);
            return content;
        } catch (NoSuchKeyException e) {
            LOG.warning(() -> "S3 | Файл отсутствует | бакет=" + bucket + trace.fields() + " | HTTP S3=404");
            throw ApiException.notFound("file", "Файл импорта не найден в хранилище");
        } catch (RuntimeException e) {
            throw unavailable("прочитать", trace, e);
        }
    }

    private ApiException unavailable(String action, ImportTrace trace, RuntimeException cause) {
        String details;
        if (cause instanceof S3Exception response) {
            details = "HTTP S3=" + response.statusCode();
            if (response.awsErrorDetails() != null && response.awsErrorDetails().errorCode() != null) {
                details += " | код S3=" + response.awsErrorDetails().errorCode();
            }
        } else {
            Throwable root = cause;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            details = "ошибка клиента=" + root.getClass().getSimpleName();
        }
        LOG.warning("S3 | Не удалось " + action + " файл | бакет=" + bucket + trace.fields() + " | " + details);
        return ApiException.serviceUnavailable("Хранилище файлов временно недоступно");
    }
}
