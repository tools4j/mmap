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
package org.tools4j.mmap.queue.impl;

import org.tools4j.mmap.core.internal.FileStores;
import org.tools4j.mmap.core.internal.LockFile;
import org.tools4j.mmap.mapping.impl.RollingFiles;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.function.IntFunction;


/**
 * Files used for a queue, named after the queue directory: the data files, ending in {@link #FILE_ENDING}, and the lock
 * files, empty files ending in {@link LockFile#ENDING}, which are only ever locked: the open, writer and reader lock
 * files, and the lock files guarding the growth of the data files, named after them by {@link LockFile#fileFor(File)},
 * one per stream of rolling files.
 */
final class QueueFiles {
    /** The file ending of the data files */
    public static final String FILE_ENDING = ".mmq";
    private static final String OPEN_LOCK_FILE_SUFFIX = "_open" + LockFile.ENDING;
    private static final String WRITER_LOCK_FILE_SUFFIX = "_writ" + LockFile.ENDING;
    private static final String READER_LOCK_FILE_SUFFIX = "_read" + LockFile.ENDING;
    private static final String META_FILE_SUFFIX = "_meta" + FILE_ENDING;
    private static final String HEADER_FILE_SUFFIX = "_head" + FILE_ENDING;
    private static final String SYNC_FILE_SUFFIX = "_sync" + FILE_ENDING;
    private static final String REPAIR_JOURNAL_FILE_SUFFIX = "_jrnl" + FILE_ENDING;
    /** Followed by the appender ID and the file ending */
    private static final String PAYLOAD_FILE_INFIX = "_data_";

    private final File queueFile;
    private final File openLockFile;
    private final File writerLockFile;
    private final File readerLockFile;
    private final File metaFile;
    private final File headerFile;
    private final File firstRollingHeaderFile;
    private final File syncFile;
    private final File repairJournalFile;
    //NOTE: lazily filled by plain writes from appender and reader threads; the race is benign: File is immutable with
    //      final fields, so a racily published instance is fully constructed, and racing threads at worst create
    //      equal duplicates
    private final File[] payloadFiles;
    private final File[] firstRollingPayloadFiles;
    private final IntFunction<File> payloadFileFactory;
    private final IntFunction<File> firstRollingPayloadFileFactory;

    /**
     * Creates the files of the queue in the given directory, named after it.
     *
     * @param queueFile the queue directory
     * @throws IllegalArgumentException if the directory has no name of its own, as the root of a file system or
     *                                  {@code .} or {@code ..}
     */
    public QueueFiles(final File queueFile) {
        final String name = queueFile.getName();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) {
            throw new IllegalArgumentException("Queue directory has no name of its own: " +
                    queueFile.getAbsolutePath());
        }
        this.queueFile = queueFile;
        this.openLockFile = new File(queueFile, queueFile.getName() + OPEN_LOCK_FILE_SUFFIX);
        this.writerLockFile = new File(queueFile, queueFile.getName() + WRITER_LOCK_FILE_SUFFIX);
        this.readerLockFile = new File(queueFile, queueFile.getName() + READER_LOCK_FILE_SUFFIX);
        this.metaFile = new File(queueFile, queueFile.getName() + META_FILE_SUFFIX);
        this.headerFile = new File(queueFile, queueFile.getName() + HEADER_FILE_SUFFIX);
        this.firstRollingHeaderFile = RollingFiles.fileForIndex(headerFile, 0);
        this.syncFile = new File(queueFile, queueFile.getName() + SYNC_FILE_SUFFIX);
        this.repairJournalFile = new File(queueFile, queueFile.getName() + REPAIR_JOURNAL_FILE_SUFFIX);
        this.payloadFiles = new File[Headers.MAX_APPENDERS];
        this.firstRollingPayloadFiles = new File[Headers.MAX_APPENDERS];
        this.payloadFileFactory = appenderId -> new File(queueFile, queueFile.getName() + PAYLOAD_FILE_INFIX +
                appenderId + FILE_ENDING);
        this.firstRollingPayloadFileFactory = appenderId -> RollingFiles.fileForIndex(payloadFile(appenderId), 0);
    }

    public String queueName() {
        return queueFile.getName();
    }

    /**
     * Returns the queue directory.
     *
     * @return the directory holding the files of the queue
     */
    public File directory() {
        return queueFile;
    }

    /**
     * Returns the open lock file, an empty file for the {@linkplain QueueOpenLock open lock} only.
     *
     * @return the open lock file
     */
    public File openLockFile() {
        return openLockFile;
    }

    /**
     * Returns the writer lock file, an empty file locked shared by every writer while it is open, so that a writer is
     * alive if the lock cannot be taken exclusively.
     *
     * @return the writer lock file
     */
    public File writerLockFile() {
        return writerLockFile;
    }

    /**
     * Returns the reader lock file, an empty file locked exclusively by a reader while it tests the writer lock, so that
     * the tests of readers never fail each other.
     *
     * @return the reader lock file
     */
    public File readerLockFile() {
        return readerLockFile;
    }

    /**
     * Creates the open, writer and reader lock files unless they exist, while the queue is created holding the open
     * lock, or when its locks are broken.
     *
     * @throws IOException if a file cannot be created
     */
    public void createLockFiles() throws IOException {
        createLockFile(openLockFile);
        createLockFile(writerLockFile);
        createLockFile(readerLockFile);
    }

    private static void createLockFile(final File file) throws IOException {
        if (!file.createNewFile() && !file.isFile()) {
            throw new IOException("Lock file was not created: " + file);
        }
    }

    public File metaFile() {
        return metaFile;
    }

    public File headerFile() {
        return headerFile;
    }

    /**
     * Returns the first header file, which exists once the queue has an entry, or an appender was created: the header
     * file itself, or the first of its rolling files.
     *
     * @param rollFiles true if the header file is rolled
     * @return the header file or the first rolling header file
     */
    public File firstHeaderFile(final boolean rollFiles) {
        return rollFiles ? firstRollingHeaderFile : headerFile;
    }

    public File syncFile() {
        return syncFile;
    }

    /**
     * Returns the repair journal file, holding the headers a repair writes when it moves entries, while it does, see
     * {@link RepairJournal}.
     *
     * @return the repair journal file
     */
    public File repairJournalFile() {
        return repairJournalFile;
    }

    public File payloadFile(final int appenderId) {
        return cached(payloadFiles, appenderId, payloadFileFactory);
    }

    /**
     * Returns the first payload file of the appender ID, which exists if the appender ID has ever mapped its payload:
     * the payload file itself, or the first of its rolling files. Cached like the payload file, so that checking its
     * existence creates no garbage.
     *
     * @param appenderId the appender ID
     * @param rollFiles  true if payload files are rolled
     * @return the payload file or the first rolling payload file
     */
    public File firstPayloadFile(final int appenderId, final boolean rollFiles) {
        return rollFiles ? cached(firstRollingPayloadFiles, appenderId, firstRollingPayloadFileFactory) :
                payloadFile(appenderId);
    }

    /** Returns the cached file, creating and caching it first if necessary (benign race, see note on the caches) */
    private static File cached(final File[] cache, final int appenderId, final IntFunction<File> factory) {
        File file = cache[appenderId];
        if (file == null) {
            file = factory.apply(appenderId);
            cache[appenderId] = file;
        }
        return file;
    }

    /**
     * Returns the data files of the queue, without the lock files.
     *
     * @return the data files
     */
    public File[] listFiles() {
        return listFiles(queueFile);
    }

    /**
     * Returns the huge page size of the file system of the given queue directory if it is {@code hugetlbfs}.
     *
     * @param directory an existing queue directory
     * @return the huge page size, or 0 if the file system is not {@code hugetlbfs}
     * @throws UncheckedIOException if the file system of the directory cannot be determined
     */
    public static long hugePageSize(final File directory) {
        try {
            return FileStores.hugePageSize(directory);
        } catch (final IOException e) {
            throw new UncheckedIOException("Determining the file system of queue directory " + directory +
                    " failed: " + e, e);
        }
    }

    /**
     * Returns the data files in the given directory, without the lock files.
     *
     * @param directory the directory
     * @return the data files, empty if the directory does not exist
     */
    public static File[] listFiles(final File directory) {
        final File[] files = directory.listFiles((dir, name) -> name.endsWith(FILE_ENDING));
        return files == null ? new File[0] : files;
    }

    /**
     * Returns the lock files of the queue: the open, writer and reader lock files, and the lock files guarding the
     * growth of the header and payload files.
     *
     * @return the lock files, empty if there are none
     */
    public File[] listLockFiles() {
        final String prefix = queueFile.getName() + "_";
        final File[] files = queueFile.listFiles((dir, name) -> name.startsWith(prefix) &&
                name.endsWith(LockFile.ENDING));
        return files == null ? new File[0] : files;
    }

    /**
     * Returns the data files and the lock files in the given directory, to delete a queue no other process can use.
     *
     * @param directory the directory
     * @return the data and lock files, empty if the directory does not exist
     */
    public static File[] listFilesAndLockFiles(final File directory) {
        final File[] files = directory.listFiles((dir, name) -> name.endsWith(FILE_ENDING) ||
                name.endsWith(LockFile.ENDING));
        return files == null ? new File[0] : files;
    }

    /**
     * Forces the data files of the queue to disk, after their mappings in this process were closed: the page cache
     * holds the pages written through the mappings, which fsync writes on Linux and macOS; on Windows, it is not
     * verified that FlushFileBuffers writes the pages of unmapped views. The lock files are not opened: they are empty,
     * and closing a channel on one would release the locks of this process on it.
     *
     * @throws IllegalStateException if opening or syncing a file fails
     */
    public void syncFiles() {
        for (final File file : listFiles()) {
            try (final FileChannel channel = FileChannel.open(file.toPath(), StandardOpenOption.WRITE)) {
                channel.force(true);
            } catch (final IOException e) {
                throw new IllegalStateException("Syncing queue file " + file + " failed: " + e, e);
            }
        }
    }

    /**
     * Deletes all data files of the queue other than the meta file, to recreate the queue while holding the open lock;
     * the lock files are kept, as other processes may hold or open locks on them
     */
    public void deleteAllButMetaFile() {
        for (final File file : listFiles()) {
            if (!file.equals(metaFile)) {
                final boolean deleted = file.delete();
                assert deleted : queueName();
            }
        }
    }

    @Override
    public String toString() {
        return "QueueFiles:queue=" + queueName();
    }
}
