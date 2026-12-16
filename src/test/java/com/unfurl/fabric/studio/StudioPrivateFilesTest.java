package com.unfurl.fabric.studio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for the owner-only atomic file adapter (LLD-fabric-studio-api, deployment journals): a replacing write completes
 * while a reader briefly holds the target open, as the history route does on Windows, and a reader only ever sees a
 * whole file; a write that must not replace never does.
 */
class StudioPrivateFilesTest {
    /** A replacing write waits out a reader that holds the target open, then publishes the whole new content. */
    @Test
    void replacesAFileAReaderHoldsOpen(@TempDir Path root) throws Exception {
        Path journal = root.resolve("journal.json");
        StudioPrivateFiles.write(journal, "{\"status\":\"RUNNING\"}".getBytes(StandardCharsets.UTF_8), false);
        CountDownLatch opened = new CountDownLatch(1);
        Thread reader = Thread.ofVirtual().start(() -> {
            try (FileChannel channel = FileChannel.open(journal, StandardOpenOption.READ)) {
                opened.countDown();
                Thread.sleep(200);
                assertThat(channel.size()).isPositive();
            } catch (Exception unexpected) {
                throw new IllegalStateException(unexpected);
            }
        });
        assertThat(opened.await(5, TimeUnit.SECONDS)).isTrue();

        StudioPrivateFiles.write(journal, "{\"status\":\"SUCCEEDED\"}".getBytes(StandardCharsets.UTF_8), true);

        reader.join();
        assertThat(Files.readString(journal)).isEqualTo("{\"status\":\"SUCCEEDED\"}");
        try (var leftovers = Files.list(root)) {
            assertThat(leftovers).as("no pending file is left behind").containsExactly(journal);
        }
    }

    /** A write that must not replace refuses an existing target, keeping its content. */
    @Test
    void neverReplacesWithoutBeingAskedTo(@TempDir Path root) throws Exception {
        Path record = root.resolve("record.json");
        StudioPrivateFiles.write(record, "first".getBytes(StandardCharsets.UTF_8), false);
        assertThatThrownBy(() -> StudioPrivateFiles.write(record, "second".getBytes(StandardCharsets.UTF_8), false))
                .isInstanceOf(FileAlreadyExistsException.class);
        assertThat(Files.readString(record)).isEqualTo("first");
    }
}
