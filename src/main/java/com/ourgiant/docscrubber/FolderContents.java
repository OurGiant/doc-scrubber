package com.ourgiant.docscrubber;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;

/**
 * The scannable files in a folder, with those in its subfolders kept apart so the user can choose
 * whether to include them. Looking stops at a limit: a directory of git repos can hold hundreds of
 * thousands of matching files (#70).
 *
 * @param direct           files directly in the folder, sorted
 * @param nested           files in its subfolders, sorted; incomplete, so not to be used, if {@code tooManyNested}
 * @param tooManyDirect    the folder itself is over the limit
 * @param tooManyNested    the folder and its subfolders together are over the limit
 * @param unreadableFolders subfolders that could not be opened and so were left out
 */
public record FolderContents(List<Path> direct, List<Path> nested, boolean tooManyDirect, boolean tooManyNested, int unreadableFolders) {

    public static final int MAX_FILES = 10_000;
    /** Also bounds the search itself, for trees that are huge but hold few supported files. */
    private static final int MAX_ENTRIES = 500_000;

    public static FolderContents read(Path folder, Predicate<Path> supported) throws IOException {
        return read(folder, supported, MAX_FILES, MAX_ENTRIES);
    }

    static FolderContents read(Path folder, Predicate<Path> supported, int maxFiles, int maxEntries) throws IOException {
        List<Path> direct = new ArrayList<>();
        List<Path> subfolders = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
            for (Path entry : entries) {
                if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    subfolders.add(entry);
                } else if (supported.test(entry) && Files.isRegularFile(entry)) {
                    if (direct.size() == maxFiles) {
                        return new FolderContents(List.of(), List.of(), true, true, 0);
                    }
                    direct.add(entry);
                }
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        direct.sort(Comparator.naturalOrder());

        Walk walk = new Walk(supported, maxFiles - direct.size(), maxEntries);
        for (Path subfolder : subfolders) {
            if (!walk.overLimit) {
                Files.walkFileTree(subfolder, walk);
            }
        }
        walk.files.sort(Comparator.naturalOrder());
        return new FolderContents(direct, walk.files, false, walk.overLimit, walk.unreadable);
    }

    public List<Path> all() {
        List<Path> all = new ArrayList<>(direct);
        all.addAll(nested);
        all.sort(Comparator.naturalOrder());
        return all;
    }

    private static final class Walk extends SimpleFileVisitor<Path> {
        private final Predicate<Path> supported;
        private final int maxFiles;
        private final int maxEntries;
        private final List<Path> files = new ArrayList<>();
        private int entries;
        private int unreadable;
        private boolean overLimit;

        private Walk(Predicate<Path> supported, int maxFiles, int maxEntries) {
            this.supported = supported;
            this.maxFiles = maxFiles;
            this.maxEntries = maxEntries;
        }

        @Override
        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
            return count();
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
            if (supported.test(file) && Files.isRegularFile(file)) {
                if (files.size() >= maxFiles) {
                    overLimit = true;
                    return FileVisitResult.TERMINATE;
                }
                files.add(file);
            }
            return count();
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException e) {
            unreadable++;
            return count();
        }

        @Override
        public FileVisitResult postVisitDirectory(Path dir, IOException e) {
            if (e != null) {
                unreadable++;
            }
            return FileVisitResult.CONTINUE;
        }

        private FileVisitResult count() {
            overLimit |= ++entries > maxEntries;
            return overLimit ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
        }
    }
}
