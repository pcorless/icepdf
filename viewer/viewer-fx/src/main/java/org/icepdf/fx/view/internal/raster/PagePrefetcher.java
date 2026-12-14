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
package org.icepdf.fx.view.internal.raster;

import org.icepdf.core.pobjects.Document;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Fetches what the pages next to the one showing draw with, for a document still being fetched
 * ({@link org.icepdf.core.pobjects.PageTree#prefetchPage}, GH-707), so turning to one draws it without a round trip
 * per object. Nothing for a document that is all there.
 * <p>
 * One page at a time on a thread of its own: each prefetch already asks for a level of objects at once, the waits are
 * on the network rather than the processor, and the render pool's workers stay free for drawing. Asked for on the FX
 * thread; a page no longer wanted is dropped from the queue, and one being fetched is let finish.
 */
public final class PagePrefetcher {

    private static final Logger logger = Logger.getLogger(PagePrefetcher.class.getName());

    /** Spreads fetched ahead of the current one. */
    static final int AHEAD = 2;
    /** Spreads fetched behind the current one. */
    static final int BEHIND = 1;

    private final ExecutorService executor = worker();
    // FX thread only: the pages queued or being fetched, in the order asked.
    private final Map<Integer, Future<?>> queued = new LinkedHashMap<>();
    // pages fetched for the current document; written by the worker.
    private volatile Set<Integer> done = ConcurrentHashMap.newKeySet();
    private volatile Document document;
    private List<Integer> lastWanted = List.of();

    // one thread, let go when idle: a view showing a local document never starts it
    private static ExecutorService worker() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                task -> {
                    Thread thread = new Thread(task, "icepdf-fx-page-prefetch");
                    thread.setDaemon(true);
                    return thread;
                });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /** Switches document, dropping what was asked for the previous one. */
    public void setDocument(Document document) {
        cancelQueued();
        lastWanted = List.of();
        done = ConcurrentHashMap.newKeySet();
        this.document = document;
    }

    /**
     * Asks for these pages, nearest first, in place of those asked for before.
     *
     * @param pages zero-based page indexes, in the order to fetch them; empty to hold
     */
    public void want(List<Integer> pages) {
        if (pages.equals(lastWanted)) return;
        lastWanted = List.copyOf(pages);
        queued.entrySet().removeIf(e -> e.getValue().isDone());
        List<Integer> drop = new ArrayList<>();
        for (Map.Entry<Integer, Future<?>> e : queued.entrySet()) {
            if (!pages.contains(e.getKey()) && e.getValue().cancel(false)) drop.add(e.getKey());
        }
        drop.forEach(queued::remove);
        Document doc = document;
        if (doc == null || doc.isFullyLoaded() || executor.isShutdown()) return;
        Set<Integer> fetched = done;
        for (int page : pages) {
            if (queued.containsKey(page) || fetched.contains(page)) continue;
            queued.put(page, executor.submit(() -> prefetch(doc, fetched, page)));
        }
    }

    private void prefetch(Document doc, Set<Integer> fetched, int page) {
        if (doc != document || doc.isFullyLoaded()) return;
        long start = System.nanoTime();
        try {
            doc.getPageTree().prefetchPage(page);
            fetched.add(page);
        } catch (RuntimeException e) {
            // best effort: drawing the page finds its objects as usual
            logger.log(Level.FINE, "Prefetch of page " + (page + 1) + " failed", e);
        }
        if (logger.isLoggable(Level.FINE)) {
            logger.fine(String.format("page %d prefetched in %d ms", page + 1,
                    (System.nanoTime() - start) / 1_000_000));
        }
    }

    /** Pages fetched for the current document so far; for tests and diagnostics. */
    public Set<Integer> fetched() {
        return Set.copyOf(done);
    }

    /** Whether nothing asked for is queued or being fetched; FX thread. */
    public boolean isIdle() {
        queued.entrySet().removeIf(e -> e.getValue().isDone());
        return queued.isEmpty();
    }

    private void cancelQueued() {
        queued.values().forEach(f -> f.cancel(false));
        queued.clear();
    }

    /** Drops what is queued and lets the thread go. */
    public void dispose() {
        cancelQueued();
        document = null;
        executor.shutdown();
    }

    /**
     * The pages beside those showing to fetch ahead, nearest first: the next ones, then the previous. Pages showing
     * are passed over without counting, their drawing fetches them.
     *
     * @param current the current page
     * @param pages   the document's page count
     * @param facing  whether pages show two to a spread, so a step is two pages
     * @param showing pages that have a layer already
     */
    public static List<Integer> neighbours(int current, int pages, boolean facing, Set<Integer> showing) {
        int step = facing ? 2 : 1;
        List<Integer> out = new ArrayList<>();
        collect(out, current, +1, AHEAD * step, pages, showing);
        collect(out, current, -1, BEHIND * step, pages, showing);
        return out;
    }

    private static void collect(List<Integer> out, int from, int direction, int count, int pages,
                                Set<Integer> showing) {
        for (int page = from + direction; count > 0 && page >= 0 && page < pages; page += direction) {
            if (showing.contains(page)) continue;
            out.add(page);
            count--;
        }
    }
}
