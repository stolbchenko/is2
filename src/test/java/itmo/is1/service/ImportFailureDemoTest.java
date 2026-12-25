package itmo.is1.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.FutureTask;

import static org.junit.jupiter.api.Assertions.*;

class ImportFailureDemoTest {
    @TempDir
    Path directory;

    @Test
    void disabledWithoutDirectory() {
        assertDoesNotThrow(() -> new ImportFailureDemo(null).afterFilePrepared(ImportTrace.forKey("imports/disabled")));
    }

    @Test
    void runtimeFailureIsConsumedOnceAndLeavesNoMarker() throws Exception {
        Files.writeString(directory.resolve("next"), "runtime-error");
        ImportFailureDemo demo = new ImportFailureDemo(directory);
        var exception = assertThrows(IllegalStateException.class, () -> demo.afterFilePrepared(ImportTrace.forKey("imports/test")));
        assertTrue(exception.getMessage().contains("RuntimeException"));
        assertFalse(Files.exists(directory.resolve("next")));
        assertFalse(Files.exists(directory.resolve("active-test")));
        assertDoesNotThrow(() -> demo.afterFilePrepared(ImportTrace.forKey("imports/second")));
    }

    @Test
    void pauseReleasesOnlyWhenMarkerIsRemoved() throws Exception {
        Files.writeString(directory.resolve("next"), "pause-after-prepare");
        ImportFailureDemo demo = new ImportFailureDemo(directory);
        var task = new FutureTask<Void>(() -> {
            demo.afterFilePrepared(ImportTrace.forKey("imports/test"));
            return null;
        });
        Thread thread = new Thread(task);
        thread.start();
        Path active = directory.resolve("active-test");
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!Files.exists(active) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(Files.exists(active));
            assertFalse(task.isDone());
            Files.delete(active);
            task.get(3, TimeUnit.SECONDS);
        } finally {
            thread.interrupt();
            thread.join(3000);
        }
    }

    @Test
    void invalidCommandIsConsumedAndReported() throws Exception {
        Files.writeString(directory.resolve("next"), "unexpected");
        assertThrows(IllegalArgumentException.class,
                () -> new ImportFailureDemo(directory).afterFilePrepared(ImportTrace.forKey("imports/test")));
        assertFalse(Files.exists(directory.resolve("active-test")));
        assertFalse(Files.exists(directory.resolve("next")));
    }
}
