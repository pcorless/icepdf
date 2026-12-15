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
package org.icepdf.core.pobjects;

import org.icepdf.core.io.source.DocumentSource;
import org.icepdf.core.io.source.HintTables;
import org.icepdf.core.io.source.RangeCache;
import org.icepdf.core.util.Library;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.icepdf.core.pobjects.FetchStats.Initiator.PREFETCH;

/**
 * Reads the objects a page draws with, a level of references at a time, every object of a level in parallel
 * (GH-707): its content streams and resources, then the fonts, images and forms they name, then those fonts'
 * descriptors and programs, and so on. Drawing the page finds the same objects one after another as it reads its
 * content, each a round trip of its own on a slow link; read ahead like this, a page costs about a round trip a
 * level. Each object of a level is fetched whole, from its start to the next object's in the cross-reference
 * ({@link Library#prefetchWholeObjects}), so its stream comes with its dictionary; reading the level then waits on
 * nothing.
 * <p>
 * Only what the page draws with is followed: not its parent, nor what an annotation or an action points at
 * elsewhere in the document ({@link #SKIPPED}), nor into another page or the page tree.
 */
final class PagePrefetch {

    private static final Logger logger = Logger.getLogger(PagePrefetch.class.getName());

    /** Keys whose references lead away from what the page draws with. */
    static final Set<Name> SKIPPED = names(
            // up and across the page tree and the document's structure
            "Parent", "Kids", "P", "StructParent", "StructParents", "B", "Thumb",
            // where links and actions go: other pages, outlines, other files
            "A", "AA", "Dest", "Next", "Prev", "First", "Last",
            // an annotation's ties to other annotations
            "Popup", "IRT",
            // nothing to draw with
            "Metadata", "PieceInfo");

    /** Kinds of object the walk doesn't go into: another page, the tree, the document's root. */
    private static final Set<Name> NOT_ENTERED = names("Page", "Pages", "Catalog", "Outlines", "StructTreeRoot",
            "StructElem");

    /** How many levels deep, and how many objects: a hostile file can make the graph as big as it likes. */
    static final int MAX_LEVELS = 16;
    static final int MAX_OBJECTS = 5000;

    /** Objects read at once; the range cache keeps its own, lower, limit on requests. */
    private static final int THREADS = 8;

    private PagePrefetch() {
    }

    /**
     * @param page      the page, its dictionary read
     * @param resources the page's resources when it inherits them from the tree, else null
     * @return the objects read
     */
    static int prefetch(Library library, Page page, Object resources) {
        Set<Reference> seen = new HashSet<>();
        if (page.getPObjectReference() != null) {
            seen.add(page.getPObjectReference());
        }
        List<Reference> level = new ArrayList<>();
        collect(page.getEntries(), level, seen);
        if (resources != null) {
            collect(resources, level, seen);
        }
        int read = 0;
        ExecutorService pool = Executors.newFixedThreadPool(THREADS, task -> {
            Thread thread = new Thread(task, "icepdf-page-prefetch");
            thread.setDaemon(true);
            return thread;
        });
        try {
            // a viewer that no longer wants the page interrupts its render: stop between levels, leaving the
            // interrupt for the caller to see
            for (int depth = 0; depth < MAX_LEVELS && !level.isEmpty() && read < MAX_OBJECTS
                    && !Thread.currentThread().isInterrupted(); depth++) {
                if (read + level.size() > MAX_OBJECTS) {
                    level = level.subList(0, MAX_OBJECTS - read);
                }
                // each object whole, at once: then reading them waits on nothing
                library.prefetchWholeObjects(level);
                List<CompletableFuture<Object>> reads = new ArrayList<>(level.size());
                for (Reference reference : level) {
                    reads.add(CompletableFuture.supplyAsync(() -> read(library, reference), pool));
                }
                read += level.size();
                List<Reference> next = new ArrayList<>();
                for (CompletableFuture<Object> pending : reads) {
                    // not interruptible, like every network wait: the bytes are on their way
                    Object object = pending.join();
                    if (object != null && !notEntered(object)) {
                        collect(object, next, seen);
                    }
                }
                level = next;
            }
        } finally {
            pool.shutdown();
        }
        return read;
    }

    /** The most {@link #prefetchHinted} fetches for one page: its section and shared groups. */
    private static final long MAX_HINTED = 32L * 1024 * 1024;
    // ranges this close share a request: about what a link sends in a round trip
    private static final int HINTED_MERGE_GAP = 64 * 1024;

    /**
     * Fetches what a linearized file's hint tables say page {@code pageIndex} is drawn with, at once and in
     * parallel: the page's own section, and the shared groups it uses (GH-707). A page whose section the
     * cross-reference puts elsewhere is taken for wrongly hinted ({@link HintTables#isPageWhereHinted}), and only
     * its shared groups, which are placed by the cross-reference, are fetched. Nothing is fetched past
     * {@link #MAX_HINTED} in all: the object walk fetches such a page as it would without hints.
     *
     * @return true when the hints were used
     */
    static boolean prefetchHinted(Library library, int pageIndex) {
        DocumentSource source = library.getDocumentSource();
        if (source.isComplete() || pageIndex < 0) {
            return false;
        }
        HintTables hints = library.getHintTables();
        if (hints == null || pageIndex >= hints.getPageCount()) {
            return false;
        }
        List<int[]> ranges = new ArrayList<>();
        long total = 0;
        if (hints.isPageWhereHinted(pageIndex)) {
            long start = hints.getPageStart(pageIndex);
            ranges.add(new int[]{(int) start, (int) (start + hints.getPageLength(pageIndex))});
            total += hints.getPageLength(pageIndex);
        }
        Set<Integer> groups = new HashSet<>();
        for (int group : hints.getPageSharedGroups(pageIndex)) {
            long start = hints.getGroupStart(group);
            // a first page's group comes with that page's section, fetched on opening
            if (start >= 0 && groups.add(group)) {
                ranges.add(new int[]{(int) start, (int) (start + hints.getGroupLength(group))});
                total += hints.getGroupLength(group);
            }
        }
        if (ranges.isEmpty() || total > MAX_HINTED) {
            return false;
        }
        // the shared groups lie close together: the bytes between them cost less than another round trip
        source.prefetchRanges(ranges, HINTED_MERGE_GAP);
        return true;
    }

    private static Object read(Library library, Reference reference) {
        try {
            return RangeCache.onBehalfOf(PREFETCH, () -> library.getObject(reference));
        } catch (RuntimeException e) {
            // it's read again, and its failure reported, when the page draws
            logger.log(Level.FINE, e, () -> "Prefetch of " + reference + " failed");
            return null;
        }
    }

    private static boolean notEntered(Object object) {
        DictionaryEntries entries = entriesOf(object);
        if (entries == null) {
            return false;
        }
        Object type = entries.get(Dictionary.TYPE_KEY);
        return type instanceof Name && NOT_ENTERED.contains(type);
    }

    private static DictionaryEntries entriesOf(Object object) {
        if (object instanceof Dictionary) {
            return ((Dictionary) object).getEntries();
        }
        return object instanceof DictionaryEntries ? (DictionaryEntries) object : null;
    }

    /** Adds the references in {@code value} not seen yet, past dictionaries and arrays held in it directly. */
    static void collect(Object value, List<Reference> into, Set<Reference> seen) {
        collect(value, into, seen, 0);
    }

    private static void collect(Object value, List<Reference> into, Set<Reference> seen, int depth) {
        if (depth > 32) {
            return;
        }
        if (value instanceof Reference) {
            if (seen.add((Reference) value)) {
                into.add((Reference) value);
            }
            return;
        }
        DictionaryEntries entries = entriesOf(value);
        if (entries != null) {
            for (Map.Entry<Name, Object> entry : entries.entrySet()) {
                if (!SKIPPED.contains(entry.getKey())) {
                    collect(entry.getValue(), into, seen, depth + 1);
                }
            }
        } else if (value instanceof List) {
            for (Object item : (List<?>) value) {
                collect(item, into, seen, depth + 1);
            }
        }
    }

    private static Set<Name> names(String... names) {
        Set<Name> set = new HashSet<>();
        Arrays.stream(names).forEach(n -> set.add(new Name(n)));
        return set;
    }
}
