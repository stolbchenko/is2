package itmo.is1.service;

import jakarta.enterprise.context.ApplicationScoped;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.logging.Logger;

/** Local, one-shot fault injection for the lab defense. Disabled unless explicitly configured. */
@ApplicationScoped
public class ImportFailureDemo {
    private static final Logger LOG = Logger.getLogger(ImportFailureDemo.class.getName());
    private final Path directory;

    public ImportFailureDemo() {
        this(demoDirectory());
    }

    ImportFailureDemo(Path directory) {
        this.directory = directory;
    }

    private static Path demoDirectory() {
        String value = System.getenv("IS1_IMPORT_DEMO_DIR");
        return value == null || value.isBlank() ? null : Path.of(value);
    }

    void afterFilePrepared(ImportTrace trace) {
        if (directory == null) {
            return;
        }
        String transactionId = trace.key().substring("imports/".length());
        Path claimed = directory.resolve("claimed-" + transactionId);
        Path active = directory.resolve("active-" + transactionId);
        try {
            // Moving within the directory ensures only one import consumes a command.
            Files.move(directory.resolve("next"), claimed);
        } catch (NoSuchFileException e) {
            return;
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось прочитать команду демонстрации", e);
        }

        try {
            String command = Files.readString(claimed).trim();
            switch (command) {
                case "runtime-error" -> {
                    LOG.warning("2PC DEMO | RuntimeException после PREPARE S3" + trace.fields());
                    throw new IllegalStateException("Демонстрационная RuntimeException после подготовки файла S3");
                }
                case "pause-after-prepare" -> {
                    Files.createFile(active);
                    LOG.info("2PC DEMO | Пауза после PREPARE S3" + trace.fields() + " | маркер=" + active.getFileName());
                    awaitRelease(active);
                }
                default -> throw new IllegalArgumentException("Неизвестная команда демонстрации импорта");
            }
        } catch (IOException e) {
            throw new IllegalStateException("Ошибка чтения команды демонстрации", e);
        } finally {
            try {
                Files.deleteIfExists(active);
                Files.deleteIfExists(claimed);
            } catch (IOException e) {
                LOG.warning("2PC DEMO | Не удалось удалить маркер" + trace.fields());
            }
        }
    }

    private void awaitRelease(Path active) {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (Files.exists(active)) {
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException("Истекло время демонстрационной паузы");
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Демонстрационная пауза прервана", e);
            }
        }
    }
}
