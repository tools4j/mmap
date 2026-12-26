/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2016-2026 tools4j.org (Marco Terzer, Anton Anufriev)
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package org.tools4j.mmap.core.internal;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.FileStore;
import java.nio.file.Files;

/**
 * The types of file systems, as reported by {@link java.nio.file.FileStore#type()}, telling file systems in memory and
 * network file systems apart. On Windows, a network drive reports the file system of the server, for instance
 * {@code NTFS}, so that it cannot be told apart.
 * <p>
 * A file that does not exist yet is looked up through its nearest existing ancestor directory, assuming that the file
 * is created on the file system of that directory, which holds unless a file system is mounted in between first.
 */
public enum FileStores {
    ;
    /** The type of the file system of huge pages on Linux */
    public static final String HUGETLBFS = "hugetlbfs";

    /**
     * Returns the type of the file system of the given file or directory, of its nearest existing ancestor if it does
     * not exist yet.
     *
     * @param file a file or directory, which may not exist yet
     * @return the file system type, for instance {@code ext4}, {@code apfs} or {@code nfs4}
     * @throws UncheckedIOException if no ancestor exists, for instance on a missing Windows drive, with a
     *                              {@link NoSuchFileException} as cause, or the file system cannot be determined
     */
    public static String type(final File file) {
        return store(file).type();
    }

    /**
     * Returns the size of the huge pages of the file system of the given file or directory if it is {@code hugetlbfs},
     * and 0 otherwise, of its nearest existing ancestor if it does not exist yet.
     *
     * @param file a file or directory, which may not exist yet
     * @return the huge page size in bytes, for instance 2097152, or 0 if the file system is not {@code hugetlbfs}
     * @throws UncheckedIOException if no ancestor exists, for instance on a missing Windows drive, with a
     *                              {@link NoSuchFileException} as cause, or the file system cannot be determined
     */
    public static long hugePageSize(final File file) {
        final FileStore store = store(file);
        try {
            return HUGETLBFS.equals(store.type()) ? store.getBlockSize() : 0;
        } catch (final IOException e) {
            throw new UncheckedIOException("Determining the huge page size of the file system of " + file +
                    " failed: " + e, e);
        }
    }

    private static FileStore store(final File file) {
        try {
            return Files.getFileStore(existing(file).toPath());
        } catch (final IOException e) {
            throw new UncheckedIOException("Determining the file system of " + file + " failed: " + e, e);
        }
    }

    /** Returns the file if it exists, else its nearest existing ancestor */
    private static File existing(final File file) throws NoSuchFileException {
        final File absolute = file.getAbsoluteFile();
        //NOTE: the parent of a missing root, a Windows drive, is null
        for (File ancestor = absolute; ancestor != null; ancestor = ancestor.getParentFile()) {
            if (ancestor.exists()) {
                return ancestor;
            }
        }
        throw new NoSuchFileException(absolute.getPath(), null, "no ancestor of the file exists");
    }

    /**
     * Returns whether the file system type is one in memory: {@code tmpfs}, {@code ramfs} or {@code hugetlbfs}.
     *
     * @param type the file system type
     * @return true if in memory
     */
    public static boolean isInMemory(final String type) {
        return switch (type) {
            case "tmpfs", "ramfs", HUGETLBFS -> true;
            default -> false;
        };
    }

    /**
     * Returns whether the file system type is a known network file system: NFS, SMB/CIFS, AFP, WebDAV, 9P, Ceph,
     * Lustre, GPFS, and the network file systems in user space {@code fuse.sshfs}, {@code fuse.glusterfs} and
     * {@code fuse.cephfs}; other file systems in user space may be local or not.
     *
     * @param type the file system type
     * @return true if a network file system
     */
    public static boolean isNetwork(final String type) {
        return switch (type) {
            case "nfs", "nfs4", "cifs", "smb3", "smbfs", "afpfs", "webdav", "davfs", "9p", "ceph", "lustre", "gpfs",
                 "fuse.sshfs", "fuse.glusterfs", "fuse.cephfs" -> true;
            default -> false;
        };
    }
}
