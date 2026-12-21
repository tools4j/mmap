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
package org.tools4j.mmap.queue.admin;

import org.tools4j.mmap.queue.api.Entry;
import org.tools4j.mmap.queue.api.EntryHeader;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.api.RecoveryRequiredException;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.impl.QueueAdminImpl;

import java.io.File;
import java.util.function.LongConsumer;
import java.util.function.Predicate;

/**
 * Administration of an existing queue, created with {@link #of(File)}: queue information, checksums, copying,
 * compaction, truncation, repair, unused files and appender IDs, see the sections below, after those applying to all
 * operations.
 *
 * <h2>All operations</h2>
 * <h3>Access</h3>
 * Each operation takes the access it needs only while it runs; a queue admin holds no resources between operations.
 * Operations reading the queue need no exclusive access, and run also while appenders are running: readers see
 * complete entries only, so they see the entries appended so far.
 * <h3 id="exclusive-access">Exclusive access</h3>
 * Operations changing the queue have exclusive access while they run: they hold the queue's open lock, the lock of its
 * {@code _open.lck} file, so that opening the queue waits until they are done, and its writer lock, the lock of its
 * {@code _writ.lck} file, which every queue instance opened for writing holds shared, so that no writer and no
 * appender is running. They fail if the queue is open for writing: close the queue instances opened for writing
 * first. Queue instances opened read-only may stay open.
 * <h3>Thread safety</h3>
 * A queue admin is thread-safe: it holds no state but the queue directory, and its operations running in several
 * threads exclude each other as they exclude other processes.
 *
 * <h2>Queue information</h2>
 * {@link #layout()} returns the layout of the queue as stored now, and {@link #size()} the number of its entries.
 * {@link #status()} returns its status, how a repair would find it, and {@link #inspect(long, EntryInspector)} passes
 * its entries one by one, the invalid ones and gaps included, for instance to list them. All three read the files of
 * the queue without opening it, so that they work also for a queue that requires recovery, and the latter two also
 * if a change was interrupted.
 *
 * <h2>Checksums</h2>
 * {@link #validateChecksums(LongConsumer)} validates the checksums of the entries appended so far, also while
 * appenders are running, or if the queue requires recovery. {@link #enableChecksums()} and {@link #disableChecksums()} switch checksums on or off, with
 * <a href="#exclusive-access">exclusive access</a>.
 * <p>
 * Queue instances opened for writing after a change use the new mode. Queue instances opened read-only before keep
 * the previous mode, in their {@linkplain Queue#layout() layout} and their readers: close and reopen them, or open
 * them after the change.
 *
 * <h2 id="copying">Copying</h2>
 * {@link #copyTo(File)} copies the queue to a new queue in another directory, with exclusive access, so that the copy
 * is a consistent snapshot; {@link #copyTo(File, boolean) copyTo(directory, false)} copies it without, also while
 * appenders are running, up to the entries appended so far. A copy validates the checksums of the entries it copies,
 * and keeps their indices.
 * <p>
 * {@link #copyTo(File, boolean, QueueLayoutConfig, Predicate, LongConsumer) copyTo(..)} also takes the layout of
 * the copy, for instance with other region sizes or checksums switched on, and a filter selecting the entries to
 * copy. The entries after a removed entry move down by one index for each entry removed before them, so indices
 * stored by applications must be adjusted for the copy; the indices of the removed entries are reported. The filter
 * also selects the corrupt entries to leave out, which fail the copy otherwise:
 * <pre>{@code
 * admin.copyTo(directory, true, admin.layout(), entry -> entry.storedChecksum() == entry.computeChecksum(),
 *         index -> System.out.println("Removed corrupt entry " + index));
 * }</pre>
 *
 * <h2 id="compaction">Compaction</h2>
 * {@link #compact()} rewrites the queue in place with one appender, with
 * <a href="#exclusive-access">exclusive access</a>, so that its entries are stored densely in one payload file or its
 * rolled files, without the space of the entries of other appenders in between. Like {@code copyTo(..)}, it validates
 * the checksums, keeps the indices, and also takes another layout and a filter removing entries;
 * {@link #deleteEntries(long...)} removes the entries with the given indices. All queue instances must be closed
 * first: instances opened before keep reading the replaced files on Linux and macOS, and replacing them fails on
 * Windows.
 * <p>
 * A compaction copies the queue into a directory inside the queue directory, syncs the copy, and then sets a flag in
 * the meta file, the point from which the compaction completes even if it is interrupted: then it replaces the queue
 * files with the copied ones, and finally writes the layout of the copy and clears the flag. While the flag is set,
 * the queue cannot be opened; an interrupted compaction is completed by the next operation with exclusive access,
 * for instance {@link #compact()} again. An interruption before the flag is set leaves the queue unchanged.
 *
 * <h2>Truncation</h2>
 * {@link #truncate(long)} removes the entries at the end of the queue, from a given size on, with
 * <a href="#exclusive-access">exclusive access</a>; the other entries keep their indices. Their payload is not
 * released, but used again by the entries appended next, see also <a href="#unused-files">Unused files</a>.
 *
 * <h2 id="repair">Repair</h2>
 * {@link #repair(RepairStrategy)} recovers a queue that was not recovered when it was opened for writing, with
 * <a href="#exclusive-access">exclusive access</a>: in {@link org.tools4j.mmap.queue.config.RecoveryMode#MANUAL
 * MANUAL} recovery mode, a queue with invalid entries, or without checksums with entries after the durable index,
 * cannot be opened for writing, failing with {@link RecoveryRequiredException}, nor can a queue whose sync to disk
 * failed. The strategy, or a decider asked for each entry, decides which entries are removed; then the entries kept are
 * synced to disk, so that the queue is clean, and opens again without recovery. Readers waiting for the recovery of
 * the queue then read it. Only entries after the durable index are removed or move, so readers of durable entries
 * only are not affected, while readers open meanwhile may find other entries at the indices they read after it.
 *
 * <h2 id="unused-files">Unused files</h2>
 * {@link #deleteUnusedFiles()} deletes the queue files no entry refers to, with exclusive access: the payload files of
 * appender IDs without entries, for instance after a truncation or of an appender that appended nothing, and the
 * rolled payload and header files after the last one an entry refers to, for instance after a truncation or created
 * ahead. Appenders create them again when needed.
 *
 * <h2 id="appender-ids">Appender IDs</h2>
 * An appender of a process that crashed keeps its ID, so that the queue has one appender less, until the first writer
 * to open after all writers are gone releases all IDs. {@link #releaseAllAppenderIds()} and
 * {@link #releaseAppenderIds(int...)} release such IDs while other writers are running. Only release the ID of an
 * appender that is no longer running: the next appender acquires the released ID, and two appenders with the same ID
 * corrupt the queue by writing to the same payload file.
 *
 * <h2 id="stale-locks">Stale locks</h2>
 * A process releases its locks of the queue files when it ends, also when it crashes, but a host that crashes on a
 * network file system may leave stale locks on the file server, until the server times them out: queue instances then
 * fail to open, and writers of another host refuse to join a writer they cannot tell from a stale lock.
 * {@link #breakLocks()} breaks them. <b>Only break the locks if no process on any host uses the queue any more</b>:
 * the locks exclude writers from each other and from admin changes, and a broken lock no longer excludes anyone.
 */
public interface QueueAdmin {
    /**
     * Reads the layout of the queue as stored now.
     *
     * @return the queue layout
     * @throws IllegalArgumentException if the queue no longer exists
     */
    QueueLayoutConfig layout();

    /**
     * Returns the number of entries of the queue, those appended so far, also if it requires recovery, found by a
     * binary search of its headers, which are dense; after a crash that left gaps,
     * {@link QueueStatus#endIndex() status().endIndex()} is exact.
     *
     * @return the number of entries
     * @throws IllegalArgumentException if the queue no longer exists
     * @throws IllegalStateException    if a change of the queue was interrupted
     */
    long size();

    /**
     * Returns the status of the queue, also while it is in use, holding its open lock shared meanwhile, so that queue
     * instances open and close only before or after: the layout, a change that was interrupted, whether a writer is
     * alive, the appender IDs held, the sync status, the end index, and the findings of the entries after the durable
     * index, as a {@linkplain #repair(RepairStrategy) repair} would find them, with the number of entries each repair
     * strategy would remove. The findings are checked only if the queue syncs, no writer is alive, and no change was
     * interrupted; as a repair does, only if the queue is not clean or its sync failed, as otherwise there are no
     * entries after the durable index.
     *
     * @return the status
     * @throws IllegalArgumentException if the queue no longer exists
     * @throws IllegalStateException    if its open lock cannot be taken in time, or reading fails
     */
    QueueStatus status();

    /**
     * Passes the entries of the queue from the given index on to the inspector, also while the queue is in use, in
     * index order, the invalid ones and gaps included, up to the end of the header files, until the inspector returns
     * false: reads the files of the queue without opening it, checking each entry as a
     * {@linkplain #repair(RepairStrategy) repair} does. While a writer appends, entries appended out of order may show
     * as gaps at the end.
     *
     * @param fromIndex the index to start at, not negative
     * @param inspector the inspector, invoked on the calling thread
     * @return the index after the last entry with a header, or after the one at which the inspector returned false
     * @throws IllegalArgumentException if the queue no longer exists, or the index is negative
     * @throws IllegalStateException    if a change of the queue was interrupted, or reading fails
     */
    long inspect(long fromIndex, EntryInspector inspector);

    /**
     * Validates the checksums of the entries appended so far, also while appenders are running, or if the queue
     * requires recovery: compares the checksum stored with each entry with the checksum computed from the entry as
     * stored now, see {@link EntryHeader#computeChecksum()}, and passes the index of each entry whose checksums differ,
     * or whose length or payload is invalid, to the given consumer, in index order. Ends at the first missing header,
     * as later entries may be appends committing out of order; {@link #inspect(long, EntryInspector)} passes them.
     *
     * @param invalidEntries receives the index of each invalid entry
     * @return the number of entries validated
     * @throws IllegalArgumentException if the queue no longer exists
     * @throws IllegalStateException    if checksums are off, a change of the queue was interrupted, or reading fails
     */
    long validateChecksums(LongConsumer invalidEntries);

    /**
     * Switches checksums on, with exclusive access: computes and stores the checksum of every entry, syncs the payload
     * files to disk and then sets the checksum mode of the layout to
     * {@link org.tools4j.mmap.queue.config.ChecksumMode#ON ON}, so that the queue is consistent if this is
     * interrupted, and calling it again completes it. Does nothing if checksums are on already.
     *
     * @return the number of entries checksummed, zero if checksums were on already
     * @throws IllegalArgumentException if the queue no longer exists
     * @throws IllegalStateException    if the queue is open for writing, its open lock cannot be taken in time, or an
     *                                  entry has an invalid length
     */
    long enableChecksums();

    /**
     * Switches checksums off, with exclusive access, setting the checksum mode of the layout to
     * {@link org.tools4j.mmap.queue.config.ChecksumMode#OFF OFF}; the checksums stored with existing entries are
     * ignored from then on. Does nothing if checksums are off already.
     *
     * @throws IllegalArgumentException if the queue no longer exists
     * @throws IllegalStateException    if the queue is open for writing, or its open lock cannot be taken in time
     */
    void disableChecksums();

    /**
     * Copies the queue to a new queue in the given directory, with the same layout, with exclusive access; same as
     * {@link #copyTo(File, boolean) copyTo(directory, true)}.
     *
     * @param directory the directory of the copy, which must not contain a queue
     * @return the number of entries copied
     * @throws IllegalArgumentException if the queue no longer exists, or the directory contains a queue
     * @throws IllegalStateException    if the queue is open for writing, its open lock cannot be taken in time, or an
     *                                  entry is corrupt
     */
    long copyTo(File directory);

    /**
     * Copies the queue to a new queue in the given directory, with the same layout, see
     * {@link #copyTo(File, boolean, QueueLayoutConfig, Predicate, LongConsumer) copyTo(..)}.
     *
     * @param directory the directory of the copy, which must not contain a queue
     * @param exclusive true to copy with exclusive access, false to copy the entries appended so far, also while
     *                  appenders are running
     * @return the number of entries copied
     * @throws IllegalArgumentException if the queue no longer exists, or the directory contains a queue
     * @throws IllegalStateException    if copying with exclusive access and the queue is open for writing or its open
     *                                  lock cannot be taken in time, or if an entry is corrupt
     */
    long copyTo(File directory, boolean exclusive);

    /**
     * Copies the entries selected by the filter to a new queue in the given directory, created with the given layout,
     * and syncs the copy to disk; see <a href="#copying">Copying</a>.
     * <p>
     * With exclusive access, the copy is a consistent snapshot of the queue; it fails if the queue is open for writing.
     * Without, it copies the entries appended so far, also while appenders are running, stopping at the first entry
     * not appended yet.
     * <p>
     * The filter gets each entry in index order, valid only during the call, and returns false to remove it. Each
     * entry it keeps is validated, comparing its stored and computed checksums, and the copy fails if they differ or
     * the entry is longer than the {@linkplain QueueLayoutConfig#maxEntryLength() max entry length} of the copy. The
     * copy keeps the indices if no entry is removed; otherwise each entry moves down by one index for each entry
     * removed before it. If the copy fails, the new queue is deleted.
     *
     * @param directory      the directory of the copy, which must not contain a queue
     * @param exclusive      true to copy with exclusive access, false to copy the entries appended so far, also while
     *                       appenders are running
     * @param layout         the layout of the copy, for instance the {@linkplain #layout() layout} of this queue
     * @param filter         returns true for each entry to copy, and false for each entry to remove
     * @param removedEntries receives the index of each removed entry, in index order
     * @return the number of entries copied
     * @throws IllegalArgumentException if the queue no longer exists, the directory contains a queue, or the layout is
     *                                  invalid
     * @throws IllegalStateException    if copying with exclusive access and the queue is open for writing or its open
     *                                  lock cannot be taken in time, or if an entry kept is corrupt or too long
     */
    long copyTo(File directory, boolean exclusive, QueueLayoutConfig layout, Predicate<? super Entry> filter,
                LongConsumer removedEntries);

    /**
     * Compacts the queue in place with the same layout, with exclusive access, see
     * <a href="#compaction">Compaction</a>.
     *
     * @return the number of entries of the compacted queue
     * @throws IllegalArgumentException if the queue no longer exists
     * @throws IllegalStateException    if the queue is open for writing, its open lock cannot be taken in time, or an
     *                                  entry is corrupt
     */
    long compact();

    /**
     * Compacts the queue in place with the given layout, keeping the entries selected by the filter, with exclusive
     * access, see <a href="#compaction">Compaction</a>. The filter, the validation and the indices of the entries are
     * as with {@link #copyTo(File, boolean, QueueLayoutConfig, Predicate, LongConsumer) copyTo(..)}: each entry moves
     * down by one index for each entry removed before it. If the compaction fails before replacing the queue files,
     * the queue is unchanged.
     *
     * @param layout         the layout of the compacted queue, for instance the {@linkplain #layout() layout} of this
     *                       queue
     * @param filter         returns true for each entry to keep, and false for each entry to remove
     * @param removedEntries receives the index of each removed entry, in index order
     * @return the number of entries of the compacted queue
     * @throws IllegalArgumentException if the queue no longer exists, or the layout is invalid
     * @throws IllegalStateException    if the queue is open for writing, its open lock cannot be taken in time, or an
     *                                  entry kept is corrupt or too long
     */
    long compact(QueueLayoutConfig layout, Predicate<? super Entry> filter, LongConsumer removedEntries);

    /**
     * Removes the entries with the given indices by compacting the queue in place, with exclusive access, see
     * <a href="#compaction">Compaction</a>: each entry after a removed entry moves down by one index for each entry
     * removed before it. Does nothing if no index is given.
     * <p>
     * Repeating a call after an interruption removes other entries if the first call completed, or if its compaction
     * was completed by the next operation: check the queue before repeating it.
     *
     * @param indices the indices of the entries to remove, each in {@code [0, size())}, in any order
     * @return the number of entries removed
     * @throws IllegalArgumentException if the queue no longer exists, or an index is invalid, removing none
     * @throws IllegalStateException    if the queue is open for writing, its open lock cannot be taken in time, or an
     *                                  entry is corrupt
     */
    long deleteEntries(long... indices);

    /**
     * Removes the entries from the given size on, with exclusive access, keeping the indices of the other entries:
     * clears their headers, from the last entry downwards, and syncs the queue files to disk, so that the queue is
     * consistent if this is interrupted, and calling it again completes it. To remove the last {@code n} entries,
     * truncate to {@code size() - n}. The files of the removed entries are kept and used again by the entries
     * appended next; {@link #deleteUnusedFiles()} deletes those no longer needed.
     *
     * @param size the number of entries to keep
     * @return the number of entries removed, zero if the queue has no more than {@code size} entries
     * @throws IllegalArgumentException if the queue no longer exists, or the size is negative
     * @throws IllegalStateException    if the queue is open for writing, or its open lock cannot be taken in time
     */
    long truncate(long size);

    /**
     * Repairs the queue with exclusive access, see <a href="#repair">Repair</a>: finds the invalid entries after the
     * durable index, all entries of a copy, whose durable index is not trusted, or of a queue that does not sync, as
     * the first writer recovering the queue does, removes entries as defined by the strategy, and, if the queue syncs,
     * syncs the entries kept to disk and marks the queue clean, also after a failed sync. Does nothing to a queue that
     * syncs, is clean, and whose sync did not fail.
     * <p>
     * The repair is consistent if interrupted, and completed by the next operation with exclusive access, for instance
     * calling it again: truncating clears the headers from the last entry downwards, and removing single entries,
     * moving the entries after them, is written ahead to a journal file; the queue cannot be opened until it is
     * complete.
     * <p>
     * After a failed sync, fix its cause first, for instance a full or failing disk. The operating system may consider
     * the entries written although they are not on disk, so the repair writes the entries kept after the durable index
     * once more before syncing them.
     *
     * @param strategy the repair strategy
     * @return the number of entries removed, gaps included
     * @throws IllegalArgumentException if the queue no longer exists
     * @throws IllegalStateException    if the queue is open for writing, its open lock cannot be taken in time, the
     *                                  queue does not sync and is to be truncated to its durable index, has no
     *                                  checksums and is to remove the invalid entries, or syncing fails
     */
    long repair(RepairStrategy strategy);

    /**
     * Repairs the queue like {@link #repair(RepairStrategy)}, asking the decider what to do with each invalid entry,
     * and, if the queue syncs but has no checksums, also with each other entry after the durable index, which cannot
     * be checked. The queue is changed only once all entries are decided, and not at all if the decider
     * {@linkplain RepairDecision#ABORT aborts} or throws. Allocates an entry; the headers of the entries kept from the
     * first one removed or rewritten are written to a journal file, 8 bytes each, not kept in memory.
     *
     * @param decider the decider, invoked on the calling thread
     * @return the number of entries removed, gaps included, 0 if the decider aborts
     * @throws IllegalArgumentException if the queue no longer exists, or the decider keeps an entry that is not
     *                                  {@linkplain EntryFinding#keepable() keepable}
     * @throws IllegalStateException    if the queue is open for writing, its open lock cannot be taken in time, or
     *                                  syncing fails
     */
    long repair(RepairDecider decider);

    /**
     * Deletes the queue files no entry refers to, with exclusive access, see <a href="#unused-files">Unused files</a>.
     * It finds the last entry of each appender ID with payload files, reading the headers backwards from the last
     * entry, down to the first entry for an appender ID without entries. Calling it again deletes nothing, unless
     * entries were removed or files created in the meantime.
     * <p>
     * On Windows, deleting a file still mapped by a queue instance fails: close all instances of the queue first.
     *
     * @return the files deleted, empty if there were none
     * @throws IllegalArgumentException if the queue no longer exists
     * @throws IllegalStateException    if the queue is open for writing, its open lock cannot be taken in time, or a
     *                                  file cannot be deleted
     */
    File[] deleteUnusedFiles();

    /**
     * Releases all appender IDs that are held, for appenders of processes that crashed without releasing them, see
     * <a href="#appender-ids">Appender IDs</a>. Only release the IDs if no appender of the queue is running, as two
     * appenders with the same ID corrupt the queue.
     *
     * @return the IDs released, in ascending order, empty if none were held
     * @throws IllegalArgumentException if the queue no longer exists
     */
    int[] releaseAllAppenderIds();

    /**
     * Releases those of the given appender IDs that are held, for appenders of processes that crashed without releasing
     * them. Only release the IDs of appenders that are no longer running, see {@link #releaseAllAppenderIds()}.
     *
     * @param ids the appender IDs, each in {@code [0, 255]}
     * @return the IDs released, in the given order, without those that were not held
     * @throws IllegalArgumentException if the queue no longer exists, or an ID is invalid, releasing none
     */
    int[] releaseAppenderIds(int... ids);

    /**
     * Breaks the locks of the queue, see <a href="#stale-locks">Stale locks</a>: tries to lock each lock file of the
     * queue, to tell which ones are locked, then deletes them all and creates them anew, so that locks held on the
     * deleted files no longer exclude anyone. <b>Only break the locks if no process on any host uses the queue any
     * more</b>: a process holding a lock, on this or another host, looks the same as a stale lock. The queue is not
     * recovered: the next writer to open recovers it as defined by its recovery mode, and releases the appender IDs of
     * the crashed host.
     *
     * @return the lock files that were locked, empty if none was
     * @throws IllegalArgumentException if the queue no longer exists
     * @throws IllegalStateException    if the queue is in use in this process, or a lock file cannot be locked, deleted
     *                                  or created, for instance if the file server keeps it open: it can close it
     */
    File[] breakLocks();

    /**
     * Returns the admin of the queue stored in the given directory.
     *
     * @param directory the queue directory
     * @return a queue admin
     * @throws IllegalArgumentException if the queue does not exist
     */
    static QueueAdmin of(final File directory) {
        return new QueueAdminImpl(directory);
    }
}
