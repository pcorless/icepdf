/*
 * Copyright 2026 Patrick Corless
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.icepdf.core.io.source;

import org.icepdf.core.pobjects.FetchStats;
import org.icepdf.core.pobjects.FetchStats.Initiator;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A remote document's bytes, fetched as the parser asks for them (GH-662).
 * <p>
 * The bytes live in a sparse temporary file the length of the document, mapped into memory. The parser reads the
 * mapping as it reads any document buffer; a range it hasn't fetched yet reads as zeros, so every reader asks for
 * its range first ({@link #ensure}, {@link #ensureUntil}, {@link #ensureAll}, {@link #prefetch}). Once a block is
 * written it never changes, so the rest of the engine's contract holds: read-only bytes, read lock-free on
 * duplicates.
 * <p>
 * Request sizes: the cache tracks small blocks, so an object read alone (a page's dictionary, say) costs a block or
 * two rather than a chunk. A stream's range reads a chunk ahead, and an object read next to bytes already here reads
 * on in the direction of that run, as far as the run is long, so a dense stretch of small objects soon arrives a
 * chunk a request. Missing runs a short gap apart share one request.
 * <p>
 * Server load: at most {@code maxConcurrent} requests are out at once, whichever threads make them.
 * <p>
 * Thread safety: any number of threads may ask for ranges at once. A thread that needs a block another thread is
 * fetching waits for that fetch instead of making its own. A block is marked present only after its bytes are
 * written, and readers learn that through this object's monitor or the fetch's future, so they see the bytes.
 */
public final class RangeCache {

    private static final Logger logger = Logger.getLogger(RangeCache.class.getName());

    // what the object and stream reads on this thread are for, when it's more than reading them (see onBehalfOf)
    private static final ThreadLocal<Initiator> ON_BEHALF_OF = new ThreadLocal<>();

    public static final int DEFAULT_CHUNK_SIZE = 64 * 1024;
    /** The unit the cache tracks and fetches in. */
    public static final int BLOCK_SIZE = 2 * 1024;
    /** The first read of an object: most dictionaries end well inside it. */
    public static final int DEFAULT_PROBE_SIZE = 512;
    /** Requests a document has out at once, by default: what a browser allows a host. */
    public static final int DEFAULT_MAX_CONCURRENT = 4;
    /** Missing runs this many blocks apart, or fewer, come in one request. */
    private static final int MERGE_GAP = 2;

    private final RangeFetcher fetcher;
    private final int length;
    private final int chunkSize;
    private final int blockSize;
    private final int probeSize;
    private final int blockCount;
    private final int maxConcurrent;
    // the requests out at once, from every thread reading the document
    private final Semaphore permits;
    private final File file;
    private final FileChannel channel;
    private final MappedByteBuffer mapped;

    // guarded by this
    private final BitSet present;
    // guarded by this: the fetch each missing block is waiting on
    private final Map<Integer, CompletableFuture<Void>> inFlight = new HashMap<>();
    private volatile boolean complete;

    private final AtomicLong bytesFetched = new AtomicLong();
    private final AtomicLong requests = new AtomicLong();

    // what the requests cost, for FetchStats: the latest of them, and totals
    /** Requests the log keeps. */
    public static final int LOG_SIZE = 1000;
    // guarded by itself
    private final ArrayDeque<LogEntry> log = new ArrayDeque<>();
    private final AtomicInteger sending = new AtomicInteger();
    private final AtomicInteger waiting = new AtomicInteger();
    private final AtomicLong retries = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private volatile long originNanos = System.nanoTime();
    // the time spent fetching (see busyNanos), guarded by itself
    private final Object clock = new Object();
    private int active;
    private long busyStartNanos;
    private long busyNanos;
    private long busyFrontierNanos = Long.MIN_VALUE;

    /** One request, as it goes. */
    private static final class LogEntry {
        final long id;
        final long startNanos;
        final long from;
        final int length;
        final Initiator initiator;
        final String thread;
        volatile long sentNanos;
        volatile long endNanos = -1;
        volatile String error;
        final FetchAttempt attempt = new FetchAttempt();

        LogEntry(long id, long startNanos, long from, int length, Initiator initiator, String thread) {
            this.id = id;
            this.startNanos = startNanos;
            this.from = from;
            this.length = length;
            this.initiator = initiator;
            this.thread = thread;
            sentNanos = startNanos;
        }
    }

    /**
     * @param fetcher   the source of the bytes; the cache closes it
     * @param chunkSize the read-ahead of a range read ({@link #ensure})
     */
    /** The most one request asks for, unless the chunk is bigger. */
    static final int MAX_REQUEST_BYTES = 4 * 1024 * 1024;

    public RangeCache(RangeFetcher fetcher, int chunkSize) throws IOException {
        this(fetcher, chunkSize, BLOCK_SIZE, DEFAULT_PROBE_SIZE, DEFAULT_MAX_CONCURRENT);
    }

    /**
     * @param fetcher   the source of the bytes; the cache closes it
     * @param chunkSize the read-ahead of a range read ({@link #ensure}), and the second window of a marker search
     * @param blockSize the unit the cache tracks and fetches in, at most the chunk size
     * @param probeSize     the first window of a marker search ({@link #ensureUntil}): an object's dictionary
     * @param maxConcurrent the requests out at once, whichever threads make them
     */
    public RangeCache(RangeFetcher fetcher, int chunkSize, int blockSize, int probeSize, int maxConcurrent)
            throws IOException {
        long total = fetcher.length();
        if (total > Integer.MAX_VALUE || total < 0) {
            throw new IOException("Document too large for a range source: " + total + " bytes");
        }
        this.fetcher = fetcher;
        this.length = (int) total;
        this.chunkSize = Math.max(1024, chunkSize);
        this.blockSize = Math.max(256, Math.min(blockSize, this.chunkSize));
        this.probeSize = Math.max(1, Math.min(probeSize, this.chunkSize));
        this.blockCount = (int) ((length + (long) this.blockSize - 1) / this.blockSize);
        this.maxConcurrent = Math.max(1, maxConcurrent);
        this.permits = new Semaphore(this.maxConcurrent, true);
        this.present = new BitSet(blockCount);
        // The length is the server's say-so, up to 2 GB, so the file must cost disk only for the blocks written.
        // That is the default on the usual Unix file systems; NTFS makes a sparse file only when asked, at
        // creation, so the name is reserved and the file created again with the SPARSE hint.
        Path path = Files.createTempFile("icepdf-range", ".pdf");
        file = path.toFile();
        file.deleteOnExit();
        FileChannel opened = null;
        try {
            Files.delete(path);
            // created again, so give it back the owner-only access createTempFile gave it: the bytes may be a
            // private document's, fetched with the caller's credentials, in a temp directory others can read
            Set<OpenOption> options = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.SPARSE,
                    StandardOpenOption.READ, StandardOpenOption.WRITE);
            opened = path.getFileSystem().supportedFileAttributeViews().contains("posix")
                    ? FileChannel.open(path, options, PosixFilePermissions.asFileAttribute(
                            EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)))
                    : FileChannel.open(path, options);
            // mapping past the end extends the file to the length
            mapped = opened.map(FileChannel.MapMode.READ_WRITE, 0, length);
            channel = opened;
        } catch (IOException | RuntimeException e) {
            if (opened != null) {
                opened.close();
            }
            file.delete();
            throw e;
        }
        complete = length == 0;
    }

    /**
     * @return the whole document as a read-only buffer; read only the ranges asked for first
     */
    public ByteBuffer getBuffer() {
        return mapped.asReadOnlyBuffer();
    }

    public int length() {
        return length;
    }

    public boolean isComplete() {
        return complete;
    }

    /**
     * @return bytes fetched so far, and the requests that fetched them
     */
    public long getBytesFetched() {
        return bytesFetched.get();
    }

    public long getRequests() {
        return requests.get();
    }

    /**
     * Stores bytes fetched some other way, starting at offset 0 (the answer to the request that found the
     * document's length). Only whole blocks count, and a last block that ends the document.
     */
    public void seed(byte[] bytes) {
        long now = System.nanoTime();
        seed(bytes, now, now, 206);
    }

    /**
     * {@link #seed(byte[])}, logged as the request that fetched them: sent at {@code startNanos}, answered with
     * {@code status} at {@code endNanos} ({@link System#nanoTime()}). The document's clock starts at its start.
     */
    public void seed(byte[] bytes, long startNanos, long endNanos, int status) {
        seed(0, bytes, startNanos, endNanos, status);
    }

    /**
     * {@link #seed(byte[], long, long, int)} for bytes starting at {@code from}, such as the document's tail
     * fetched alongside its first chunk. Only the blocks they cover whole count, and a last block that ends the
     * document.
     */
    public void seed(long from, byte[] bytes, long startNanos, long endNanos, int status) {
        if (from < 0 || from >= length) {
            return;
        }
        originNanos = Math.min(originNanos, startNanos);
        LogEntry entry = new LogEntry(requests.incrementAndGet(), startNanos, from, bytes.length, Initiator.OPEN,
                Thread.currentThread().getName());
        entry.attempt.status = status;
        entry.endNanos = endNanos;
        synchronized (clock) {
            addBusy(startNanos, endNanos);
        }
        record(entry);
        int start = (int) from;
        int end = (int) Math.min(length, from + bytes.length);
        bytesFetched.addAndGet(end - start);
        int first = (start + blockSize - 1) / blockSize;
        int last = end == length ? blockCount - 1 : end / blockSize - 1;
        if (first > last) {
            return;
        }
        int blockStart = first * blockSize;
        int blockEnd = (int) Math.min(length, (long) (last + 1) * blockSize);
        ByteBuffer target = mapped.duplicate();
        target.position(blockStart);
        target.put(bytes, blockStart - start, blockEnd - blockStart);
        finish(new int[]{first, last}, null);
    }

    /**
     * Runs {@code task} with the object and stream reads it makes on this thread logged as made for
     * {@code initiator}: a prefetch that works by reading objects ({@code PageTree.prefetchPage}) shows as one.
     */
    public static <T> T onBehalfOf(Initiator initiator, Supplier<T> task) {
        Initiator previous = ON_BEHALF_OF.get();
        ON_BEHALF_OF.set(initiator);
        try {
            return task.get();
        } finally {
            if (previous != null) {
                ON_BEHALF_OF.set(previous);
            } else {
                ON_BEHALF_OF.remove();
            }
        }
    }

    /**
     * Makes {@code [from, from + count)} readable, clipped to the document. A fetch it makes reads ahead to a
     * chunk past {@code from}, over bytes not fetched yet: what follows a stream is often read next.
     */
    public void ensure(long from, long count) throws IOException {
        ensure(from, count, Initiator.STREAM);
    }

    /**
     * {@link #ensure(long, long)}, for {@code initiator}'s sake.
     */
    public void ensure(long from, long count, Initiator initiator) throws IOException {
        if (complete || count <= 0) {
            return;
        }
        long start = Math.max(0, from);
        long end = Math.min(length, from + count);
        if (start >= end) {
            return;
        }
        int first = (int) (start / blockSize);
        int last = (int) ((end - 1) / blockSize);
        int readAhead = (int) ((Math.min(length, start + chunkSize) - 1) / blockSize);
        // a range that ends where fetched bytes begin is likely one of a run read backward: read behind too
        int after = presentFrom(last + 1, 1);
        int readBehind = after > 0 ? Math.max(0, first - after) : first;
        fetchBlocks(first, last, readBehind, readAhead, initiator);
    }

    /**
     * Makes {@code [from, to)} readable and nothing more.
     */
    private void ensureExactly(int from, int to, Initiator initiator) throws IOException {
        if (!complete && from < to) {
            int first = from / blockSize;
            int last = (to - 1) / blockSize;
            fetchBlocks(first, last, first, last, initiator);
        }
    }

    /**
     * Makes the bytes from {@code from} up to and including the first of the {@code markers} after it readable,
     * or to the end of the document when there's none. The first window is small, for a dictionary; if the
     * marker isn't in it, the object is likely a stream's, and the windows grow from a chunk.
     *
     * @return the offset just past the marker found, or the document's length when none was
     */
    public int ensureUntil(int from, byte[]... markers) throws IOException {
        int start = Math.max(0, from);
        int searched = start;
        int longest = 0;
        for (byte[] marker : markers) {
            longest = Math.max(longest, marker.length);
        }
        // first a probe, to the end of the block it ends in: a small object costs a block or two
        long probeEnd = ((long) start + probeSize + blockSize - 1) / blockSize * blockSize;
        int window = (int) (probeEnd - start);
        // next to bytes already here: likely one of a run of objects read in turn, so read on in the direction
        // the run is going, as far as the run is long (up to a chunk). Two objects that only happen to sit side
        // by side cost a block more; a dense run of them reaches a chunk a request in a few requests.
        int run = fetchedRun(start);
        while (true) {
            int end = (int) Math.min(length, (long) start + window);
            if (run != 0 && end > start && !complete) {
                int first = start / blockSize;
                int last = (end - 1) / blockSize;
                int behind = run > 0 ? Math.max(0, first - run) : first;
                int ahead = run < 0 ? Math.min(blockCount - 1, last - run) : last;
                fetchBlocks(first, last, behind, ahead, Initiator.OBJECT);
                run = 0;
            } else {
                ensureExactly(start, end, Initiator.OBJECT);
            }
            int scanFrom = Math.max(start, searched - longest + 1);
            int found = -1;
            int foundLength = 0;
            for (byte[] marker : markers) {
                int at = indexOf(marker, scanFrom, end);
                if (at >= 0 && (found < 0 || at < found)) {
                    found = at;
                    foundLength = marker.length;
                }
            }
            if (found >= 0) {
                int past = found + foundLength;
                // and the byte after it: "stream" CR is followed by LF, which, left unfetched at the end of a
                // block, reads as 0, so the stream would start a byte early and its data be off by one
                if (past < length) {
                    ensureExactly(past, past + 1, Initiator.OBJECT);
                }
                return past;
            }
            if (end >= length) {
                return length;
            }
            searched = end;
            // grow the read-ahead: a big object usually means a big stream
            window = (int) Math.min((long) window * 4, Integer.MAX_VALUE / 2);
            // end on a block boundary, so the next window's start isn't a sliver
            window = (int) Math.min(Integer.MAX_VALUE / 2,
                    ((long) start + window + blockSize - 1) / blockSize * blockSize - start);
        }
    }

    /**
     * Fetches a window at each of the {@code offsets}, in parallel, up to the concurrency limit: the start of
     * objects about to be read, such as every page's dictionary. Windows close together share a request. What a
     * window doesn't hold is read as usual later; a failed window is left for then too.
     *
     * @param offsets where the objects start
     */
    public void prefetch(int[] offsets) {
        if (complete || offsets.length == 0) {
            return;
        }
        int[] sorted = offsets.clone();
        Arrays.sort(sorted);
        List<int[]> windows = new ArrayList<>();
        for (int offset : sorted) {
            if (offset < 0 || offset >= length) {
                continue;
            }
            int end = (int) Math.min(length, ((long) offset + probeSize + blockSize - 1) / blockSize * blockSize);
            int[] previous = windows.isEmpty() ? null : windows.get(windows.size() - 1);
            if (previous != null && offset <= previous[1] + MERGE_GAP * blockSize) {
                previous[1] = Math.max(previous[1], end);
            } else {
                windows.add(new int[]{offset, end});
            }
        }
        prefetchWindows(windows);
    }

    /**
     * Fetches each of the {@code ranges} ({@code [start, end)}) whole, in parallel, up to the concurrency limit:
     * objects about to be read whose extent is known, such as from one start to the next in the cross-reference
     * ({@code PageTree.prefetchPage}). Ranges close together share a request. A failed range is left to be read
     * as usual later.
     */
    public void prefetchRanges(List<int[]> ranges) {
        prefetchRanges(ranges, 0);
    }

    /**
     * As {@link #prefetchRanges(List)}, with ranges up to {@code mergeGap} bytes apart sharing a request too:
     * for ranges known to be wanted together, a page's shared objects say, where the bytes between them cost
     * less than a round trip of their own.
     */
    public void prefetchRanges(List<int[]> ranges, int mergeGap) {
        if (complete || ranges.isEmpty()) {
            return;
        }
        List<int[]> sorted = new ArrayList<>(ranges.size());
        for (int[] range : ranges) {
            int start = Math.max(0, range[0]);
            int end = Math.min(length, range[1]);
            if (start < end) {
                sorted.add(new int[]{start, end});
            }
        }
        sorted.sort((a, b) -> Integer.compare(a[0], b[0]));
        List<int[]> windows = new ArrayList<>();
        for (int[] range : sorted) {
            int[] previous = windows.isEmpty() ? null : windows.get(windows.size() - 1);
            if (previous != null && range[0] <= previous[1] + Math.max(MERGE_GAP * blockSize, mergeGap)) {
                previous[1] = Math.max(previous[1], range[1]);
            } else {
                windows.add(range);
            }
        }
        prefetchWindows(windows);
    }

    private void prefetchWindows(List<int[]> windows) {
        if (windows.isEmpty()) {
            return;
        }
        if (windows.size() == 1) {
            prefetchWindow(windows.get(0));
            return;
        }
        int threads = Math.min(maxConcurrent, windows.size());
        ExecutorService pool = Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "icepdf-range-prefetch");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<CompletableFuture<Void>> pending = new ArrayList<>(windows.size());
            for (int[] window : windows) {
                pending.add(CompletableFuture.runAsync(() -> prefetchWindow(window), pool));
            }
            // not interruptible, like every wait here: the bytes are on their way
            CompletableFuture.allOf(pending.toArray(new CompletableFuture[0])).join();
        } finally {
            pool.shutdown();
        }
    }

    private void prefetchWindow(int[] window) {
        try {
            ensureExactly(window[0], window[1], Initiator.PREFETCH);
        } catch (IOException | RuntimeException e) {
            logger.log(Level.FINE, "A prefetch failed; its objects are read when asked for", e);
        }
    }

    /**
     * Fetches whatever is still missing: for work that needs every byte (saving, signature digests, rebuilding
     * a damaged file's index).
     */
    public void ensureAll() throws IOException {
        if (!complete) {
            fetchBlocks(0, blockCount - 1, 0, blockCount - 1, Initiator.WHOLE_FILE);
        }
    }

    private int indexOf(byte[] marker, int from, int to) {
        ByteBuffer view = mapped.duplicate();
        outer:
        for (int i = from, last = to - marker.length; i <= last; i++) {
            for (int j = 0; j < marker.length; j++) {
                if (view.get(i + j) != marker[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /**
     * Fetches the missing blocks of {@code [first, last]}; a fetch that reaches {@code last} carries on to
     * {@code readAhead} while the blocks there are missing too, and one that starts at {@code first} back to
     * {@code readBehind}.
     */
    private void fetchBlocks(int first, int last, int readBehind, int readAhead, Initiator initiator)
            throws IOException {
        Initiator onBehalfOf = ON_BEHALF_OF.get();
        if (onBehalfOf != null && (initiator == Initiator.OBJECT || initiator == Initiator.STREAM)) {
            initiator = onBehalfOf;
        }
        List<CompletableFuture<Void>> waits = new ArrayList<>();
        // each batch is one request: the runs of missing blocks it brings, gaps of a block or two between them included
        List<List<int[]>> batches = new ArrayList<>();
        List<CompletableFuture<Void>> mine = new ArrayList<>();
        synchronized (this) {
            int end = last;
            if (isMissing(last)) {
                while (end < readAhead && isMissing(end + 1)) {
                    end++;
                }
            }
            int begin = first;
            if (isMissing(first)) {
                while (begin > readBehind && isMissing(begin - 1)) {
                    begin--;
                }
            }
            int runStart = -1;
            for (int c = begin; c <= end + 1; c++) {
                boolean missing = c <= end && isMissing(c);
                if (c <= end && !present.get(c) && inFlight.containsKey(c)) {
                    CompletableFuture<Void> other = inFlight.get(c);
                    if (!waits.contains(other)) {
                        waits.add(other);
                    }
                }
                if (missing && runStart < 0) {
                    runStart = c;
                } else if (!missing && runStart >= 0) {
                    int[] run = {runStart, c - 1};
                    List<int[]> previous = batches.isEmpty() ? null : batches.get(batches.size() - 1);
                    if (previous != null && run[0] - previous.get(previous.size() - 1)[1] - 1 <= MERGE_GAP) {
                        // a short gap costs less than a request of its own
                        previous.add(run);
                    } else {
                        List<int[]> request = new ArrayList<>();
                        request.add(run);
                        batches.add(request);
                        mine.add(new CompletableFuture<>());
                    }
                    CompletableFuture<Void> future = mine.get(mine.size() - 1);
                    for (int r = run[0]; r <= run[1]; r++) {
                        inFlight.put(r, future);
                    }
                    runStart = -1;
                }
            }
        }
        IOException failure = null;
        for (int i = 0; i < batches.size(); i++) {
            List<int[]> request = batches.get(i);
            try {
                fetchRequest(request, initiator);
            } catch (Error e) {
                // an OutOfMemoryError, say: release this batch's blocks and the ones not yet tried, or every
                // later reader of them would wait forever on a future no one completes
                for (int j = i; j < batches.size(); j++) {
                    for (int[] run : batches.get(j)) {
                        finish(run, new RangeFetchException("Fetch abandoned: " + e, e));
                    }
                    mine.get(j).completeExceptionally(e);
                }
                throw e;
            } catch (IOException | RuntimeException e) {
                for (int[] run : request) {
                    finish(run, e);
                }
                mine.get(i).completeExceptionally(e);
                if (failure == null) {
                    failure = e instanceof RangeFetchException ? (IOException) e
                            : new RangeFetchException("Could not fetch bytes "
                            + request.get(0)[0] * (long) blockSize + " on: " + e, e);
                }
                continue;
            }
            for (int[] run : request) {
                finish(run, null);
            }
            mine.get(i).complete(null);
        }
        if (failure != null) {
            throw failure;
        }
        for (CompletableFuture<Void> wait : waits) {
            try {
                // not interruptible, like the fetch itself (HttpRangeFetcher): the bytes are on their way
                wait.join();
            } catch (CompletionException e) {
                // the other thread's fetch failed; try once ourselves
                logger.log(Level.FINE, "A shared fetch failed, retrying", e.getCause());
                fetchBlocks(first, last, first, last, initiator);
                return;
            }
        }
    }

    /**
     * @return the blocks fetched in a row just before {@code offset}'s block (or from it, when it's here),
     * negated: a run read forward; else those just after it: a run read backward; 0 for neither
     */
    private int fetchedRun(int offset) {
        int block = offset / blockSize;
        int before = presentFrom(block, -1);
        if (before == 0 && block > 0) {
            before = presentFrom(block - 1, -1);
        }
        return before > 0 ? -before : presentFrom(block + 1, 1);
    }

    /**
     * @return the blocks fetched in a row from {@code block} in {@code step}'s direction, at most a chunk's worth
     */
    private synchronized int presentFrom(int block, int step) {
        int most = Math.max(1, chunkSize / blockSize);
        int count = 0;
        for (int b = block; b >= 0 && b < blockCount && count < most && present.get(b); b += step) {
            count++;
        }
        return count;
    }

    // guarded by this
    private boolean isMissing(int block) {
        return block < blockCount && !present.get(block) && !inFlight.containsKey(block);
    }

    /**
     * Fetches a request's runs, in spans of at most {@link #MAX_REQUEST_BYTES}.
     */
    private void fetchRequest(List<int[]> runs, Initiator initiator) throws IOException {
        // No request is bigger than MAX_REQUEST_BYTES (or a chunk, if that's bigger). The runs come from a
        // window or a /Length, the document's say-so, and one request reads its answer whole into the heap
        // before it's written to the file: a stream with a wrong /Length could ask for most of a 2 GB document
        // at once. A longer span goes as several requests in turn.
        int maxBlocks = Math.max(1, Math.max(MAX_REQUEST_BYTES, chunkSize) / blockSize);
        List<int[]> piece = new ArrayList<>();
        int pieceStart = -1;
        for (int[] run : runs) {
            int block = run[0];
            while (block <= run[1]) {
                if (pieceStart < 0) {
                    pieceStart = block;
                }
                int room = pieceStart + maxBlocks - 1;
                if (block > room) {
                    fetchSpan(piece, initiator);
                    piece = new ArrayList<>();
                    pieceStart = block;
                    room = block + maxBlocks - 1;
                }
                int end = Math.min(run[1], room);
                piece.add(new int[]{block, end});
                block = end + 1;
            }
        }
        if (!piece.isEmpty()) {
            fetchSpan(piece, initiator);
        }
    }

    /**
     * Fetches the span of a request's runs in one go, and writes only the runs: the gaps between them are
     * already here, or another thread's to write.
     */
    private void fetchSpan(List<int[]> runs, Initiator initiator) throws IOException {
        int from = runs.get(0)[0] * blockSize;
        int to = (int) Math.min(length, (long) (runs.get(runs.size() - 1)[1] + 1) * blockSize);
        byte[] bytes = new byte[to - from];
        LogEntry entry = new LogEntry(requests.incrementAndGet(), System.nanoTime(), from, bytes.length, initiator,
                Thread.currentThread().getName());
        record(entry);
        // not interruptible: the viewer interrupts the renders it cancels, and the bytes are wanted anyway
        busy();
        waiting.incrementAndGet();
        permits.acquireUninterruptibly();
        waiting.decrementAndGet();
        sending.incrementAndGet();
        entry.sentNanos = System.nanoTime();
        try {
            fetcher.fetch(from, bytes, 0, bytes.length, entry.attempt);
        } catch (IOException | RuntimeException e) {
            entry.error = String.valueOf(e.getMessage() != null ? e.getMessage() : e);
            failures.incrementAndGet();
            throw e;
        } finally {
            entry.endNanos = System.nanoTime();
            idle(entry.endNanos);
            retries.addAndGet(entry.attempt.retries);
            sending.decrementAndGet();
            permits.release();
        }
        ByteBuffer target = mapped.duplicate();
        for (int[] run : runs) {
            int start = run[0] * blockSize;
            int end = (int) Math.min(length, (long) (run[1] + 1) * blockSize);
            target.position(start);
            target.put(bytes, start - from, end - start);
        }
        bytesFetched.addAndGet(bytes.length);
    }

    private void record(LogEntry entry) {
        synchronized (log) {
            log.addLast(entry);
            while (log.size() > LOG_SIZE) {
                log.removeFirst();
            }
        }
    }

    /**
     * @return what fetching has cost so far
     */
    public FetchStats stats() {
        List<FetchStats.Request> recent;
        synchronized (log) {
            recent = new ArrayList<>(log.size());
            for (LogEntry e : log) {
                long end = e.endNanos;
                recent.add(new FetchStats.Request(e.id, millis(e.startNanos - originNanos), e.from, e.length,
                        e.initiator, e.thread, millis(e.sentNanos - e.startNanos),
                        end < 0 ? -1 : millis(end - e.sentNanos), end < 0 ? 0 : e.attempt.status,
                        e.attempt.retries, e.attempt.retryWaitMillis, e.error));
            }
        }
        BitSet here;
        synchronized (this) {
            here = (BitSet) present.clone();
        }
        return new FetchStats(length, bytesFetched.get(), requests.get(), sending.get(), waiting.get(),
                maxConcurrent, retries.get(), failures.get(), millis(busyNanos()), complete,
                recent, here, blockSize);
    }

    /** A request is about to be sent, or to wait its turn: the clock runs from the first one out. */
    private void busy() {
        synchronized (clock) {
            if (active++ == 0) {
                busyStartNanos = System.nanoTime();
            }
        }
    }

    /** A request is answered or has failed: the clock stops with the last one out. */
    private void idle(long endNanos) {
        synchronized (clock) {
            if (--active == 0) {
                addBusy(busyStartNanos, endNanos);
            }
        }
    }

    /**
     * Adds a span of fetching, less what it shares with those before it. Spans come in about the order they
     * start: the busy periods one after another, and the seeds of opening (the first chunk, then the tail) ahead
     * of them, so a frontier is enough to keep an overlap from counting twice. Guarded by {@link #clock}.
     */
    private void addBusy(long startNanos, long endNanos) {
        long from = Math.max(startNanos, busyFrontierNanos);
        if (endNanos > from) {
            busyNanos += endNanos - from;
        }
        busyFrontierNanos = Math.max(busyFrontierNanos, endNanos);
    }

    /** @return the time at least one request was out or waiting to go, overlaps counted once */
    private long busyNanos() {
        synchronized (clock) {
            long total = busyNanos;
            if (active > 0) {
                long from = Math.max(busyStartNanos, busyFrontierNanos);
                total += Math.max(0, System.nanoTime() - from);
            }
            return total;
        }
    }

    private static long millis(long nanos) {
        return Math.max(0, nanos / 1_000_000);
    }

    private synchronized void finish(int[] run, Exception failure) {
        for (int c = run[0]; c <= run[1]; c++) {
            inFlight.remove(c);
            if (failure == null) {
                present.set(c);
            }
        }
        if (failure == null && present.cardinality() == blockCount) {
            complete = true;
        }
    }

    /**
     * Releases the temporary file; the buffer must no longer be read.
     */
    public void close() {
        fetcher.close();
        try {
            channel.close();
        } catch (IOException e) {
            logger.log(Level.FINE, "Error closing the range cache file", e);
        }
        if (!file.delete()) {
            logger.fine(() -> "Could not delete " + file + " now; it goes on exit");
        }
    }
}
