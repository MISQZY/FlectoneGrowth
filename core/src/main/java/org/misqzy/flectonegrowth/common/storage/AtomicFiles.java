package org.misqzy.flectonegrowth.common.storage;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Atomic UTF-8 file persistence helper: ensures parent directories exist, writes to
 * a sibling {@code .tmp} file, flushes and {@code fsync}s to disk, then replaces the
 * target via {@code ATOMIC_MOVE} (falling back to {@code REPLACE_EXISTING}).
 */
public final class AtomicFiles {

    @FunctionalInterface
    public interface WriterConsumer {
        void write(Writer writer) throws IOException;
    }

    private AtomicFiles() {}

    public static void writeUtf8(Path target, String content) throws IOException {
        writeUtf8(target, writer -> writer.write(content));
    }

    public static void writeUtf8(Path target, WriterConsumer consumer) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent, target.getFileName().toString() + ".", ".tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp.toFile());
                 OutputStreamWriter writer = new OutputStreamWriter(fos, StandardCharsets.UTF_8)) {
                consumer.write(writer);
                writer.flush();
                fos.getChannel().force(true);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException cleanupEx) {
                e.addSuppressed(cleanupEx);
            }
            if (e instanceof IOException io) throw io;
            throw new IOException("Atomic write to " + target.getFileName() + " failed: " + e.getMessage(), e);
        }
    }
}
