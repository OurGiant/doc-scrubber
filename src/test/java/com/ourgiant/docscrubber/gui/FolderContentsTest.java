package com.ourgiant.docscrubber.gui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FolderContentsTest {

    private static final Predicate<Path> TXT = p -> p.toString().endsWith(".txt");

    @TempDir
    Path dir;

    @Test
    void filesInSubfoldersAreKeptApartFromTheFoldersOwn() throws IOException {
        Path b = file("b.txt");
        Path a = file("a.txt");
        file("ignored.bin");
        Path deep = file("sub/deeper/c.txt");
        FolderContents contents = FolderContents.read(dir, TXT);
        assertEquals(List.of(a, b), contents.direct());
        assertEquals(List.of(deep), contents.nested());
        assertEquals(List.of(a, b, deep), contents.all());
        assertFalse(contents.tooManyDirect() || contents.tooManyNested());
    }

    @Test
    void theLimitCoversTheFolderAndItsSubfoldersTogether() throws IOException {
        file("a.txt");
        file("sub/b.txt");
        file("sub/c.txt");
        assertFalse(FolderContents.read(dir, TXT, 3, 100).tooManyNested());
        FolderContents over = FolderContents.read(dir, TXT, 2, 100);
        assertTrue(over.tooManyNested());
        assertFalse(over.tooManyDirect());
        assertEquals(1, over.direct().size());
    }

    @Test
    void aFolderOverTheLimitByItselfOffersNothing() throws IOException {
        file("a.txt");
        file("b.txt");
        FolderContents over = FolderContents.read(dir, TXT, 1, 100);
        assertTrue(over.tooManyDirect());
        assertTrue(over.direct().isEmpty());
    }

    @Test
    void theSearchStopsInAHugeTreeWithFewSupportedFiles() throws IOException {
        for (int i = 0; i < 20; i++) {
            file("sub/" + i + ".bin");
        }
        assertTrue(FolderContents.read(dir, TXT, 100, 10).tooManyNested());
    }

    @Test
    void aMissingFolderIsAnError() {
        assertThrows(NoSuchFileException.class, () -> FolderContents.read(dir.resolve("gone"), TXT));
    }

    private Path file(String name) throws IOException {
        Path file = dir.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "x");
    }
}
