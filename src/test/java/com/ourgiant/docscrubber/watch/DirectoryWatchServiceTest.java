package com.ourgiant.docscrubber.watch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DirectoryWatchServiceTest {

    /** Long enough for the OS to deliver events and the 750 ms debounce to run out, with room to spare on a busy CI machine. */
    private static void settle() throws InterruptedException {
        Thread.sleep(2500);
    }

    @Test
    void reportsANewFileOnceEvenWhenWrittenInSeveralSteps(@TempDir Path dir) throws Exception {
        List<Path> seen = new CopyOnWriteArrayList<>();
        DirectoryWatchService service = new DirectoryWatchService(seen::add);
        try {
            service.setWatchedDirectories(List.of(dir));
            Path file = dir.resolve("report.txt");
            Files.writeString(file, "part one ");
            for (int i = 0; i < 5; i++) {
                Thread.sleep(100);
                Files.writeString(file, "more ", java.nio.file.StandardOpenOption.APPEND);
            }
            settle();
            assertEquals(List.of(file), seen);
        } finally {
            service.shutdown();
        }
    }

    @Test
    void reportsAFileOverwrittenOrReplacedUnderTheSameName(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("report.txt"), "first version");
        List<Path> seen = new CopyOnWriteArrayList<>();
        DirectoryWatchService service = new DirectoryWatchService(seen::add);
        try {
            service.setWatchedDirectories(List.of(dir));
            Thread.sleep(300);
            Files.writeString(file, "second version");
            settle();
            assertEquals(List.of(file), seen, "overwritten in place");

            Path replacement = Files.writeString(Files.createTempFile("replacement", ".txt"), "third version");
            seen.clear();
            Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING);
            settle();
            assertEquals(List.of(file), seen, "replaced by a move");
        } finally {
            service.shutdown();
        }
    }
}
