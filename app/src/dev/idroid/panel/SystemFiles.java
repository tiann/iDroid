// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;

import static java.nio.file.FileVisitResult.CONTINUE;

/** Files owned by one installation. The phone's home is also the parent of the other systems. */
final class SystemFiles {
    private static final String MOVING = ".detaching-system";
    private static final String TRASH = ".removing-system";
    private static final String[] PARTS = {
            "root", "disks", ".ikernel-shm", "firmware", "root.new", "fwprep-scratch", "gpu", "mac-guide-seen", "setup-by-script"
    };

    static Path trash(File home) {
        return home.toPath().resolve(TRASH);
    }

    static boolean pending(File home) {
        return Files.isDirectory(trash(home), LinkOption.NOFOLLOW_LINKS);
    }

    static boolean interrupted(File home) {
        return Files.isDirectory(home.toPath().resolve(MOVING), LinkOption.NOFOLLOW_LINKS);
    }

    // 只有全部移入暂存区后才允许清理。中途退出则在下次切入或再次卸载之前原路退回。
    static void recover(File home) throws IOException {
        Path dir = home.toPath(), moving = dir.resolve(MOVING);
        if (Files.notExists(moving, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(moving, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid staging directory");
        // Restore root last. Never replace a path created after interruption.
        for (int i = PARTS.length - 1; i >= 0; i--) {
            Path saved = moving.resolve(PARTS[i]);
            if (!Files.notExists(saved, LinkOption.NOFOLLOW_LINKS)) Files.move(saved, dir.resolve(PARTS[i]));
        }
        Files.delete(moving);
    }

    // 锁内只移动明确属于目标系统的项目。绝不递归删除 home，iPhone 和其他系统共用它。
    static Path detach(File home) throws IOException {
        recover(home);
        Path dir = home.toPath(), root = dir.resolve("root");
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                || !Files.exists(root.resolve("sbin/launchd"))) {
            throw new IOException("No installed system");
        }
        if (!Files.notExists(trash(home), LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Previous cleanup still pending");
        Path moving = Files.createDirectory(dir.resolve(MOVING));
        try {
            for (String part : PARTS) {
                Path source = dir.resolve(part);
                if (!part.equals("root") && Files.notExists(source, LinkOption.NOFOLLOW_LINKS)) continue;
                Files.move(source, moving.resolve(part), StandardCopyOption.ATOMIC_MOVE);
            }
            return Files.move(moving, trash(home), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException failure) {
            try { recover(home); } catch (IOException rollback) { failure.addSuppressed(rollback); }
            throw failure;
        }
    }

    /** Retry only the detached tree. Even a new installation at the old path is left alone. */
    static void purge(Path old) throws IOException {
        if (!old.getFileName().toString().equals(TRASH) ||
                !Files.isDirectory(old.getParent(), LinkOption.NOFOLLOW_LINKS) ||
                !Files.isDirectory(old, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid removal directory");
        // 固件中存在绝对和相对链接。只删除链接本身，不跟随目标。
        Files.walkFileTree(old, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) throws IOException {
                File f = dir.toFile();
                if (!f.canWrite() && !f.setWritable(true)) throw new IOException("Read-only directory");
                return CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(dir);
                return CONTINUE;
            }
        });
    }
}
