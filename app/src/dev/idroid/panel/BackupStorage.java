// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.function.Predicate;

/** Unpublished work can be removed independently of the two usable Data trees. */
final class BackupStorage {
    final File base, incoming, saved;

    BackupStorage(File base) {
        this.base = base;
        incoming = new File(base, "incoming");
        saved = new File(base, "saved");
    }

    boolean unfinished() {
        return Files.exists(incoming.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    // Called only on the installer queue under DISCARD admission. A retry never
    // promotes itself to a new discard, even if saved appeared since the tap.
    boolean cleanup(Predicate<File> remove) {
        return Files.isDirectory(base.toPath(), LinkOption.NOFOLLOW_LINKS)
                && remove.test(incoming) && Files.notExists(incoming.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    boolean discard(Predicate<File> remove) {
        // A crash after the rename leaves a retryable directory, never a partial
        // tree that could be offered to the user for exchange.
        return cleanup(remove) && saved.renameTo(incoming) && cleanup(remove);
    }

    enum Outcome { SWITCHED, UNCHANGED, UNKNOWN }

    /** A worker can die on either side of RENAME_EXCHANGE. Require both directory
     * identities to agree before reporting a definite result. Never retry a swap. */
    static final class Exchange {
        private final File active, other;
        private final Object original, candidate;

        Exchange(File active, File other) {
            this.active = active;
            this.other = other;
            original = key(active);
            candidate = key(other);
        }

        private static Object key(File directory) {
            try {
                BasicFileAttributes a = Files.readAttributes(directory.toPath(),
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return a.isDirectory() ? a.fileKey() : null;
            } catch (IOException | RuntimeException unavailable) {
                return null;
            }
        }

        Outcome outcome() {
            if (original == null || candidate == null || original.equals(candidate)) return Outcome.UNKNOWN;
            Object now = key(active), saved = key(other);
            if (candidate.equals(now) && original.equals(saved)) return Outcome.SWITCHED;
            if (original.equals(now) && candidate.equals(saved)) return Outcome.UNCHANGED;
            return Outcome.UNKNOWN;
        }
    }
}
