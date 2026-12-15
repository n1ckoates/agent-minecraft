package dev.mcpreview;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RuntimeFilesTest {
    @TempDir Path dir;

    private RuntimeFiles.Item library() throws IOException {
        Path source = Files.writeString(dir.resolve("legacy.jar"), "abc");
        Path target = RuntimeFiles.libraryPath(dir, "org/example/1/example-1.jar");
        return new RuntimeFiles.Item(target, "https://example.invalid/example.jar",
                "a9993e364706816aba3e25717850c26c9cd0d89d", 3, source);
    }

    @Test void keepsFullLibraryPaths() throws Exception {
        assertEquals(dir.resolve("libraries/org/example/1/example-1.jar"), library().path());
        assertThrows(IOException.class, () -> RuntimeFiles.libraryPath(dir, "../options.txt"));
        assertThrows(IOException.class, () -> RuntimeFiles.libraryPath(dir, "/accounts"));
    }

    @Test void migratesOnceAndDetectsSameSizeChanges() throws Exception {
        var item = library();
        RuntimeFiles.fetch(null, item);
        var before = Files.getLastModifiedTime(item.path());
        Files.writeString(item.legacy(), "old");
        RuntimeFiles.fetch(null, item);
        assertEquals("abc", Files.readString(item.path()));
        assertEquals(before, Files.getLastModifiedTime(item.path()));

        Files.writeString(item.path(), "bad");
        Files.writeString(item.legacy(), "abc");
        assertThrows(FileAlreadyExistsException.class, () -> RuntimeFiles.fetch(null, item));
        assertThrows(FileAlreadyExistsException.class, () -> RuntimeFiles.publish(item.legacy(), item));
        assertEquals("bad", Files.readString(item.path()));
    }

    @Test void racingWritersReuseTheWinnerAndLeaveNoPartialFiles() throws Exception {
        var item = library();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> { RuntimeFiles.fetch(null, item); return null; });
            var b = pool.submit(() -> { RuntimeFiles.fetch(null, item); return null; });
            a.get();
            b.get();
        }
        RuntimeFiles.publish(item.legacy(), item);
        assertEquals("abc", Files.readString(item.path()));
        try (var files = Files.list(item.path().getParent())) {
            assertEquals(java.util.List.of(item.path()), files.toList());
        }
    }
}
