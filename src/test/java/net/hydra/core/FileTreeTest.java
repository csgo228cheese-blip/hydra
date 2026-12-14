package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Deleting a server means deleting a directory that the operator may have filled with worlds,
 * symlinks and files a mod wrote. Two things must never happen: something outside the tree is
 * deleted, and the filesystem root is deleted.
 */
class FileTreeTest {

    @Test
    void aNestedTreeIsRemovedButItsParentSurvives(@TempDir Path dir) throws IOException {
        Path root = dir.resolve("server");
        Files.createDirectories(root.resolve("plugins/config"));
        Files.createDirectories(root.resolve("world"));
        Files.writeString(root.resolve("world/level.dat"), "x");
        Files.writeString(root.resolve("eula.txt"), "eula=true");
        Files.writeString(root.resolve("plugins/config/a.yml"), "y");

        FileTree.deleteRecursively(root);

        assertFalse(Files.exists(root));
        assertTrue(Files.exists(dir), "the parent directory is not ours to delete");
    }

    @Test
    void deletingSomethingThatIsNotThereIsANoOp(@TempDir Path dir) throws IOException {
        FileTree.deleteRecursively(dir.resolve("never-existed"));
    }

    @Test
    void aSymlinkIsDeletedAsALinkAndItsTargetIsLeftAlone(@TempDir Path dir) throws IOException {
        Path outside = dir.resolve("precious");
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("keep.txt"), "do not delete me");
        Path root = dir.resolve("server");
        Files.createDirectories(root);
        try {
            Files.createSymbolicLink(root.resolve("escape"), outside);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "this platform does not let the test create a symlink: " + e.getMessage());
        }

        FileTree.deleteRecursively(root);

        assertFalse(Files.exists(root));
        assertTrue(Files.exists(outside.resolve("keep.txt")),
                "deleting a server must not follow a symlink out of its own directory");
    }

    @Test
    void theFilesystemRootIsRefused(@TempDir Path dir) {
        Path filesystemRoot = dir.getRoot();
        assertThrows(IllegalArgumentException.class, () -> FileTree.deleteRecursively(filesystemRoot));
        assertTrue(Files.exists(filesystemRoot));
    }

    @Test
    void sizeCountsFilesAndSubdirectoriesWithoutFollowingLinks(@TempDir Path dir) throws IOException {
        Path root = dir.resolve("server");
        Files.createDirectories(root.resolve("world"));
        Files.writeString(root.resolve("world/level.dat"), "0123456789");
        Files.writeString(root.resolve("eula.txt"), "01234");

        assertEquals(15, FileTree.size(root));
        assertEquals(0, FileTree.size(dir.resolve("missing")));
    }
}
