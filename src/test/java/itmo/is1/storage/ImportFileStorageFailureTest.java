package itmo.is1.storage;

import itmo.is1.service.ImportTrace;
import itmo.is1.service.ApiException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.EOFException;
import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ImportFileStorageFailureTest {
    @ParameterizedTest
    @ValueSource(strings = {"prepare", "commit", "delete", "read"})
    void unexpectedNetworkRuntimeExceptionReturnsServiceUnavailable(String operation) throws Exception {
        ImportFileStorage files = new ImportFileStorage();
        S3Client broken = (S3Client) Proxy.newProxyInstance(S3Client.class.getClassLoader(),
                new Class<?>[]{S3Client.class}, (proxy, method, args) -> {
                    throw new IllegalStateException(new EOFException("Unexpected end of file from server"));
                });
        var field = ImportFileStorage.class.getDeclaredField("s3");
        field.setAccessible(true);
        field.set(files, broken);
        var bucket = ImportFileStorage.class.getDeclaredField("bucket");
        bucket.setAccessible(true);
        bucket.set(files, "test");

        ApiException error = assertThrows(ApiException.class, () -> {
            switch (operation) {
                case "prepare" -> files.prepare(ImportTrace.forKey("imports/test"), new byte[]{1});
                case "commit" -> files.commit(ImportTrace.forKey("imports/test"));
                case "delete" -> files.delete(ImportTrace.forKey("imports/test"));
                case "read" -> files.read(ImportTrace.forKey("imports/test"));
                default -> throw new AssertionError(operation);
            }
        });
        assertEquals(503, error.getStatus());
    }
}
