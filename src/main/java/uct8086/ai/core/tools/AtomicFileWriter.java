package uct8086.ai.core.tools;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Same-directory temp-file + fsync (best-effort) + atomic-move writer for {@code write_file}.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>The target is never truncated/half-written: content is fully written to a temp
 *       file in the target's directory, flushed (best-effort {@code FileChannel.force}),
 *       then moved over the target with {@code ATOMIC_MOVE + REPLACE_EXISTING}.</li>
 *   <li>If atomic move is unsupported, falls back to a plain move in the same directory
 *       (normally rename-atomic on POSIX/NTFS) and still removes any temp file.</li>
 *   <li>Append mode copies the existing target into the temp file first, then appends,
 *       so the final replacement is atomic and preserves the original on failure.</li>
 *   <li>Any failure deletes the temp file and leaves the original target untouched.</li>
 * </ul>
 */
public class AtomicFileWriter {

    private static final Logger log = LoggerFactory.getLogger(AtomicFileWriter.class);
    /** Per-target in-JVM lock so concurrent writers do not race the final move. */
    private static final ConcurrentHashMap<String, Object> TARGET_LOCKS = new ConcurrentHashMap<>();

    /** Test seam: move {@code source} over {@code target}. */
    @FunctionalInterface
    public interface FileMover {
        void move(Path source, Path target, boolean atomic) throws IOException;
    }

    private final FileMover mover;

    public AtomicFileWriter() {
        this(AtomicFileWriter::defaultMove);
    }

    public AtomicFileWriter(FileMover mover) {
        this.mover = mover != null ? mover : AtomicFileWriter::defaultMove;
    }

    /**
     * Atomically write (or append) bytes to {@code target}.
     */
    public void write(Path target, byte[] content, boolean append) throws IOException {
        if (target == null) {
            throw new IOException("Target path is required");
        }
        Path parent = target.getParent();
        if (parent == null) {
            throw new IOException("Target has no parent directory: " + target);
        }
        if (Files.isDirectory(target)) {
            throw new IOException("Target is a directory: " + target);
        }
        byte[] bytes = content == null ? new byte[0] : content;
        Path temp = null;
        try {
            String fileName = target.getFileName() == null ? "file" : target.getFileName().toString();
            String prefix = ".uct8086-" + fileName + "-";
            if (prefix.length() > 48) {
                prefix = prefix.substring(0, 48);
            }
            if (prefix.length() < 3) {
                prefix = ".uct8086-";
            }
            temp = Files.createTempFile(parent, prefix, ".tmp");
            try (FileChannel out = FileChannel.open(temp,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                if (append && Files.exists(target) && Files.isRegularFile(target)) {
                    try (FileChannel in = FileChannel.open(target, StandardOpenOption.READ)) {
                        long size = in.size();
                        long position = 0;
                        while (position < size) {
                            long transferred = in.transferTo(position, size - position, out);
                            if (transferred <= 0) {
                                break;
                            }
                            position += transferred;
                        }
                    }
                }
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    out.write(buffer);
                }
                try {
                    out.force(true);
                } catch (IOException | UnsupportedOperationException fsyncFailure) {
                    log.debug("[FILE-WRITE] fsync not supported/best-effort skipped: {}",
                            fsyncFailure.getMessage());
                }
            }
            String lockKey = target.toAbsolutePath().normalize().toString();
            Object lock = TARGET_LOCKS.computeIfAbsent(lockKey, ignored -> new Object());
            synchronized (lock) {
                try {
                    mover.move(temp, target, true);
                } catch (AtomicMoveNotSupportedException | UnsupportedOperationException atomicUnsupported) {
                    mover.move(temp, target, false);
                }
            }
            temp = null; // moved successfully; nothing to clean up
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // Best-effort cleanup; leave no partial target behind.
                }
            }
        }
    }

    private static void defaultMove(Path source, Path target, boolean atomic) throws IOException {
        if (atomic) {
            Files.move(source, target,
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } else {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
