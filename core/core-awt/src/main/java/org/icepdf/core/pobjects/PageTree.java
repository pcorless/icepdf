/*
 * Copyright 2006-2019 ICEsoft Technologies Canada Corp.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the
 * License. You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an "AS
 * IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 * express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */
package org.icepdf.core.pobjects;

import org.icepdf.core.pobjects.graphics.WatermarkCallback;
import org.icepdf.core.util.Library;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * <p>This class represents a document's page tree which defines the ordering
 * of pages in the document.  The tree structure allows a user to quickly
 * open a document containing thousands of pages.  The tree contains nodes of
 * two types, page tree nodes and page nodes, where page tree nodes are
 * intermediate nodes and pages are leaves.  A simple example of this tree structure
 * is a single page tree node that references all of the document's page
 * objects directly.</p>
 * <br>
 * <p>The page tree is accessible via the document catalog and can be traversed
 * to display a desired page or extracts its content.<p>
 *
 * @see org.icepdf.core.pobjects.Page
 * @see org.icepdf.core.pobjects.Catalog
 * @since 2.0
 */
public class PageTree extends Dictionary {

    private static final Logger logger = Logger.getLogger(PageTree.class.getName());

    public static final Name TYPE = new Name("Pages");
    public static final Name PARENT_KEY = new Name("Parent");
    public static final Name COUNT_KEY = new Name("Count");
    public static final Name MEDIABOX_KEY = new Name("MediaBox");
    public static final Name CROPBOX_KEY = new Name("CropBox");
    public static final Name KIDS_KEY = new Name("Kids");
    public static final Name ROTATE_KEY = new Name("Rotate");
    public static final Name RESOURCES_KEY = new Name("Resources");

    // Number of leaf nodes
    private int kidsCount = 0;
    // this node's direct kids, read by render threads without the init() lock.  Published as one
    // snapshot so a walk never pairs one /Kids list with another list's cache or counts; a delete
    // resets the node and the next init() publishes a fresh snapshot.
    private volatile Kids kids;
    // pointer to parent page tree
    private PageTree parent;
    // inheritable page boundary data.
    private PRectangle mediaBox;
    private PRectangle cropBox;
    // inheritable Resources
    private Resources resources;
    // loaded resource flag, we can't use null check as some trees don't have
    // resources. 
    private boolean loadedResources;
    private WatermarkCallback watermarkCallback;
    // prefetchPage's walks, by page: one in flight, or done (true); a stopped walk's entry is removed.  An empty
    // map allocates its table on first use, so nodes that never prefetch pay little
    private final ConcurrentHashMap<Integer, CompletableFuture<Boolean>> pagePrefetches = new ConcurrentHashMap<>();
    // walks started, for tests
    final AtomicInteger pagePrefetchWalks = new AtomicInteger();

    /**
     * Inheritable rotation factor by child pages.
     */
    protected float rotationFactor = 0;

    /**
     * Indicates that the PageTree has a rotation factor which should be respected.
     */
    protected boolean isRotationFactor = false;

    /**
     * Creates a new instance of a PageTree.
     *
     * @param l document library.
     * @param h PageTree dictionary entries.
     */
    public PageTree(Library l, DictionaryEntries h) {
        super(l, h);
    }

    /**
     * Reset the pages initialized flag and as a result subsequent calls to
     * this PageTree may trigger a call to init().
     */
    public void resetInitializedState() {
        inited = false;
    }

    /**
     * Initiate the PageTree.
     */
    public synchronized void init() {
        if (inited) {
            return;
        }

        Object parentTree = library.getObject(entries, PARENT_KEY);
        if (parentTree instanceof PageTree) {
            parent = (PageTree) parentTree;
        }
        kidsCount = library.getNumber(entries, COUNT_KEY).intValue();
        kids = new Kids((List) library.getObject(entries, KIDS_KEY));
        // Rotation is only respected if child pages do not have their own
        // rotation value.
        Object tmpRotation = library.getObject(entries, ROTATE_KEY);
        if (tmpRotation != null) {
            rotationFactor = ((Number) tmpRotation).floatValue();
            // mark that we have an inheritable value
            isRotationFactor = true;
        }
        inited = true;

    }

    /**
     * Gets the media box boundary defined by this page tree.  The media box is a
     * required page entry and can be inherited from its parent page tree.
     *
     * @return media box boundary in user space units.
     */
    public PRectangle getMediaBox() {
        if (!inited) {
            init();
        }

        if (mediaBox != null) {
            return mediaBox;
        }
        // compute into a local and publish once so concurrent callers never see
        // the field mid-resolution (same lazy-init publication fix as Page).
        PRectangle box = null;
        // add all of the pages media box dimensions to a vector and process
        List boxDimensions = (List) (library.getObject(entries, MEDIABOX_KEY));
        if (boxDimensions != null) {
            box = new PRectangle(boxDimensions);
        }
        // If mediaBox is null check with the parent pages, as media box is inheritable
        if (box == null) {
            PageTree pageTree = getParent();
            while (pageTree != null && box == null) {
                box = pageTree.getMediaBox();
                if (box == null) {
                    pageTree = pageTree.getParent();
                }
            }
        }
        mediaBox = box;
        return box;
    }

    /**
     * Gets the crop box boundary defined by this page tree.  The media box is a
     * required page entry and can be inherited from its parent page tree.
     *
     * @return crop box boundary in user space units.
     */
    public PRectangle getCropBox() {
        if (!inited) {
            init();
        }

        if (cropBox != null) {
            return cropBox;
        }
        // compute into a local and publish once: assigning the raw box first and
        // then the media-box intersection let a concurrent caller return the
        // intermediate (un-intersected) box -- a page-dimension race.
        PRectangle box = null;
        // add all of the pages crop box dimensions to a vector and process
        List boxDimensions = (List) (library.getObject(entries, CROPBOX_KEY));
        if (boxDimensions != null) {
            box = new PRectangle(boxDimensions);
        }
        // Default value of the cropBox is the MediaBox if not set implicitly
        PRectangle mediaBox = getMediaBox();
        if (box == null && mediaBox != null) {
            box = (PRectangle) mediaBox.clone();
        } else if (mediaBox != null) {
            // PDF 1.5 spec states that the media box should be intersected with the
            // crop box to get the new box. But we only want to do this if the
            // cropBox is not the same as the mediaBox
            box = mediaBox.createCartesianIntersection(box);
        }
        cropBox = box;
        return box;
    }

    /**
     * Gets the Resources defined by this PageTree.  The Resources entry can
     * be inherited by the child Page objects.
     * <br>
     * The caller is responsible for disposing of the returned Resources object.
     *
     * @return Resources associates with the PageTree
     */
    public synchronized Resources getResources() {
        // make sure we synchronize this to avoid a false resource grab.
        if (!loadedResources) {
            loadedResources = true;
            resources = library.getResources(entries, RESOURCES_KEY);
        }
        return resources;
    }

    /**
     * Gets the page tree node that is the immediate parent of this one.
     *
     * @return parent page tree;  null, if this is the root page tree.
     */
    public PageTree getParent() {
        return parent;
    }

    /**
     * Gets the page number of the page specified by a reference.
     *
     * @param r reference to a page in the page tree.
     * @return page number of the specified reference.  If no page is found, -1
     * is returned.
     */
    public int getPageNumber(Reference r) {
        Object obj = library.getObject(r);
        if (obj instanceof Page) {
            Page pg = (Page) library.getObject(r);
            if (pg == null) return -1;
            //        pg.init();
            int globalIndex = 0;
            Reference currChildRef = r;
            Reference currParentRef = pg.getParentReference();
            PageTree currParent = pg.getParent();
            while (currParentRef != null && currParent != null) {
                currParent.init();
                Kids parentKids = currParent.kids;
                int refIndex = parentKids.references.indexOf(currChildRef);
                if (refIndex < 0)
                    return -1;
                int localIndex = 0;
                for (int i = 0; i < refIndex; i++) {
                    Object pageOrPages = currParent.getPageOrPagesPotentiallyNotInitedFromReferenceAt(parentKids, i);
                    if (pageOrPages instanceof Page) {
                        localIndex++;
                    } else if (pageOrPages instanceof PageTree) {
                        PageTree peerPageTree = (PageTree) pageOrPages;
                        peerPageTree.init();
                        localIndex += peerPageTree.getNumberOfPages();
                    }
                }
                globalIndex += localIndex;
                currChildRef = currParentRef;
                currParentRef = (Reference) currParent.entries.get(PARENT_KEY);
                currParent = currParent.parent;
            }
            return globalIndex;
        }
        return -1;
    }

    private Object getPageOrPagesPotentiallyNotInitedFromReferenceAt(Kids kids, int index) {
        WeakReference<Object> pageOrPages = kids.pageOrPages.get(index);
        Object pageOrPage = pageOrPages != null ? pageOrPages.get() : null;
        if (pageOrPage == null) {
            // a racing thread may load it too; the library hands both the same instance.
            pageOrPage = library.getObject((Reference) kids.references.get(index));
            kids.pageOrPages.set(index, new WeakReference<>(pageOrPage));
        }
        return pageOrPage;
    }

    /**
     * A kid not read yet has no page count, so finding a page reads the kids before it one after another: over a
     * network, a round trip each. Those it will read are asked for together first (GH-707): as many as there are
     * before the page, taking each unread kid for one page.
     */
    private void prefetchKidsBefore(Kids kids, int globalIndex) {
        if (library.getDocumentSource().isComplete()) {
            return;
        }
        int[] counts = kids.pageCounts;
        List<Reference> unread = new ArrayList<>();
        int soFar = 0;
        for (int i = 0; i < kids.references.size() && soFar <= globalIndex; i++) {
            if (counts[i] > 0) {
                soFar += counts[i];
            } else {
                if (kids.references.get(i) instanceof Reference) {
                    unread.add((Reference) kids.references.get(i));
                }
                soFar++;
            }
        }
        if (unread.size() > 1) {
            library.prefetchWholeObjects(unread);
        }
    }

    private Page getPagePotentiallyNotInitedByRecursiveIndex(int globalIndex) {
        if (!inited) {
            init();
        }
        Kids kids = this.kids;
        int globalIndexSoFar = 0;
        int numLocalKids = kids.references.size();
        int[] counts = kids.pageCounts;
        prefetchKidsBefore(kids, globalIndex);
        Object pageOrPages;
        for (int i = 0; i < numLocalKids; i++) {
            if (counts[i] > 0 && globalIndex >= globalIndexSoFar + counts[i]) {
                globalIndexSoFar += counts[i];
                continue;
            }
            pageOrPages = getPageOrPagesPotentiallyNotInitedFromReferenceAt(kids, i);
            if (pageOrPages instanceof Page) {
                counts[i] = 1;
                if (globalIndex == globalIndexSoFar)
                    return (Page) pageOrPages;
                globalIndexSoFar++;
            } else if (pageOrPages instanceof PageTree) {
                PageTree childPageTree = (PageTree) pageOrPages;
                childPageTree.init();
                int numChildPages = childPageTree.getNumberOfPages();
                counts[i] = Math.max(0, numChildPages);
                if (globalIndex >= globalIndexSoFar && globalIndex < (globalIndexSoFar + numChildPages)) {
                    return childPageTree.getPagePotentiallyNotInitedByRecursiveIndex(
                            globalIndex - globalIndexSoFar);
                }
                globalIndexSoFar += numChildPages;
            }
            // corner case where pages didn't have "pages" key.
            else if (pageOrPages instanceof DictionaryEntries) {
                DictionaryEntries dictionary = (DictionaryEntries) pageOrPages;
                if (dictionary.containsKey(new Name("Kids"))) {
                    PageTree childPageTree = new PageTree(library, dictionary);
                    childPageTree.init();
                    int numChildPages = childPageTree.getNumberOfPages();
                    counts[i] = Math.max(0, numChildPages);
                    if (globalIndex >= globalIndexSoFar && globalIndex < (globalIndexSoFar + numChildPages)) {
                        return childPageTree.getPagePotentiallyNotInitedByRecursiveIndex(
                                globalIndex - globalIndexSoFar);
                    }
                    globalIndexSoFar += numChildPages;
                }

            }
        }
        return null;
    }

    /**
     * Sets a page watermark implementation to be painted on top of the page
     * content.  Watermark can be specified for each page or once by calling
     * document.setWatermark().
     *
     * @param watermarkCallback watermark implementation.
     */
    protected void setWatermarkCallback(WatermarkCallback watermarkCallback) {
        this.watermarkCallback = watermarkCallback;
    }

    /**
     * In a PDF file there is a root Pages object, which contains
     * children Page objects, as well as children PageTree objects,
     * all arranged in a tree.
     * getNumberOfPages() exists in every PageTree object, giving
     * the number of Page objects under it, recursively.
     * So, each PageTree object would have a different number of pages,
     * and only the root PageTree objects would have a number
     * representative of the whole Document.
     *
     * @return Total number of Page objects under this PageTree
     */
    public int getNumberOfPages() {
        if (!inited) {
            init();
        }
        return kidsCount;
    }

    /**
     * Gets a Page from the PDF file, locks it for the user,
     * initializes the Page, and returns it.
     * <br>
     * icepdf uses a caching and memory management mechanism
     * to reduce the CPU, I/O, and time to access a Page,
     * which requires a locking and releasing protocol.
     * Calls to the <code>getPage</code> must be matched with
     * corresponding calls to <code>releasePage</code>.
     * Calls cannot be nested, meaning that <code>releasePage</code>
     * must be called before a subsequent invocation of
     * <code>getPage</code> for the same <code>pageIndex</code>.
     *
     * @param pageNumber Zero-based index of the Page to return.
     * @return The requested Page.
     */
    public Page getPage(int pageNumber) {
        if (pageNumber < 0)
            return null;
        Page page = getPagePotentiallyNotInitedByRecursiveIndex(pageNumber);
        // pass in the watermark, even null to wipe a previous watermark
        if (page != null) {
            page.setWatermarkCallback(watermarkCallback);
            page.setPageIndex(pageNumber);
        }
        return getPagePotentiallyNotInitedByRecursiveIndex(pageNumber);
    }

    /**
     * Get the page reference for the specified page number.
     *
     * @param pageNumber zero-based indox of page to find reference of.
     * @return found page reference or null if number could not be resolved.
     */
    public Reference getPageReference(int pageNumber) {
        if (pageNumber < 0)
            return null;
        Page p = getPagePotentiallyNotInitedByRecursiveIndex(pageNumber);
        if (p != null) {
            return p.getPObjectReference();
        }
        return null;
    }

    /**
     * Returns a summary of the PageTree dictionary values.
     *
     * @return dictionary values.
     */
    public String toString() {
        return "PAGES= " + entries.toString();
    }

    /**
     * For a document still being fetched ({@link Document#setUrl(java.net.URL, UrlLoadOptions)}), fetches every
     * page's dictionary at once, a level of the page tree at a time, with a few requests in parallel. Call it
     * before reading every page's size, for a scroll view or thumbnails: one page at a time, each would wait its
     * own turn on the network. For any other document it does nothing.
     *
     * @since 8.1
     */
    public void prefetchPages() {
        if (library.getDocumentSource().isComplete()) {
            return;
        }
        if (!inited) {
            init();
        }
        List<PageTree> level = new ArrayList<>();
        level.add(this);
        // a broken or hostile tree can point back at an ancestor, or list a node twice: each node is walked once,
        // known by its reference, as a weakly cached node can come back a new instance
        Set<Reference> visited = new HashSet<>();
        if (getPObjectReference() != null) {
            visited.add(getPObjectReference());
        }
        while (!level.isEmpty()) {
            List<Reference> references = new ArrayList<>();
            for (PageTree tree : level) {
                for (Object kid : tree.kids.references) {
                    if (kid instanceof Reference) {
                        references.add((Reference) kid);
                    }
                }
            }
            library.prefetchObjects(references);
            List<PageTree> next = new ArrayList<>();
            for (PageTree tree : level) {
                Kids treeKids = tree.kids;
                for (int i = 0; i < treeKids.references.size(); i++) {
                    if (!(treeKids.references.get(i) instanceof Reference)
                            || !visited.add((Reference) treeKids.references.get(i))) {
                        continue;
                    }
                    Object kid = tree.getPageOrPagesPotentiallyNotInitedFromReferenceAt(treeKids, i);
                    if (kid instanceof PageTree) {
                        PageTree child = (PageTree) kid;
                        child.init();
                        next.add(child);
                    }
                }
            }
            level = next;
        }
    }

    /**
     * For a document still being fetched ({@link Document#setUrl(java.net.URL, UrlLoadOptions)}), reads what a page
     * draws with ahead of drawing it: its content streams and resources, the fonts, images and forms they name, and
     * what those use in turn, a level at a time with every object of a level fetched in parallel. Drawing would find
     * the same objects one after another, each a round trip of its own; call this when a page is about to be shown,
     * such as on going to it. Its annotations' appearances come too, but not what they or the page link to.
     * An interrupt stops it between levels. For any other document it does nothing.
     * <p>
     * A page is walked once: a call while another thread walks the same page waits for that walk, and one after
     * it has finished returns at once. A walk that was stopped is taken over by the next caller.
     *
     * @param pageIndex zero-based index of the page
     * @since 8.1
     */
    public void prefetchPage(int pageIndex) {
        if (library.getDocumentSource().isComplete() || pageIndex < 0) {
            return;
        }
        while (!Thread.currentThread().isInterrupted()) {
            CompletableFuture<Boolean> mine = new CompletableFuture<>();
            CompletableFuture<Boolean> other = pagePrefetches.putIfAbsent(pageIndex, mine);
            if (other == null) {
                walk(pageIndex, mine);
                return;
            }
            try {
                // interruptible, unlike the walk's own waits: a caller that no longer wants the page leaves
                if (other.get()) {
                    return;
                }
                // that walk was stopped: go round and take it over
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (ExecutionException e) {
                return;
            }
        }
    }

    private void walk(int pageIndex, CompletableFuture<Boolean> mine) {
        boolean done = false;
        try {
            pagePrefetchWalks.incrementAndGet();
            // a linearized file says where the page's objects are: they're asked for now, while the tree is
            // walked down to the page, and the walk below finds them on their way (GH-707)
            CompletableFuture<Boolean> hinted = CompletableFuture.supplyAsync(
                    () -> PagePrefetch.prefetchHinted(library, pageIndex), task -> {
                        Thread thread = new Thread(task, "icepdf-hinted-prefetch");
                        thread.setDaemon(true);
                        thread.start();
                    });
            if (!inited) {
                init();
            }
            Page page = getPagePotentiallyNotInitedByRecursiveIndex(pageIndex);
            if (page != null) {
                // not waiting for the hinted bytes first: a read of them waits on them only when it gets there,
                // and what the hints leave out (some writers keep a page's objects in another page's section) is
                // asked for meanwhile, rather than a round trip later
                PagePrefetch.prefetch(library, page, inheritedResources(page));
            }
            try {
                // not interruptible, like every network wait: the bytes are on their way
                hinted.join();
            } catch (CompletionException e) {
                logger.log(Level.FINE, "A hinted prefetch failed; the page's objects are found as usual", e);
            }
            done = !Thread.currentThread().isInterrupted();
        } finally {
            if (!done) {
                pagePrefetches.remove(pageIndex, mine);
            }
            mine.complete(done);
        }
    }

    /**
     * @return the resources a page without its own takes from the nearest node above it that has them, or null
     */
    private Object inheritedResources(Page page) {
        if (page.getEntries().containsKey(RESOURCES_KEY)) {
            return null;
        }
        DictionaryEntries node = page.getEntries();
        Set<Object> visited = new HashSet<>();
        for (int depth = 0; depth < 64; depth++) {
            Object parent = node.get(Page.PARENT_KEY);
            if (parent == null || !visited.add(parent)) {
                return null;
            }
            Object resolved = library.getObject(parent);
            if (resolved instanceof Dictionary) {
                node = ((Dictionary) resolved).getEntries();
            } else if (resolved instanceof DictionaryEntries) {
                node = (DictionaryEntries) resolved;
            } else {
                return null;
            }
            Object resources = node.get(RESOURCES_KEY);
            if (resources != null) {
                return resources;
            }
        }
        return null;
    }

    /**
     * One node's direct kids, as read by one {@link #init()}.
     */
    private static final class Kids {
        // references to the kids, pages or intermediate Pages nodes, in /Kids order.
        final List references;
        // the loaded kid at each index, weakly held; the library is the instance of record.
        final AtomicReferenceArray<WeakReference<Object>> pageOrPages;
        // pages under each kid (1 for a page, the subtree's /Count for a Pages node; 0 not yet known),
        // learned as kids are visited: a lookup steps over a counted kid without loading it, so page
        // n of a flat tree no longer loads (and, once the weak kids are collected, re-parses) the n
        // page dictionaries before it.  Racing writers store the same value.
        final int[] pageCounts;

        Kids(List references) {
            this.references = references;
            pageOrPages = new AtomicReferenceArray<>(references.size());
            pageCounts = new int[references.size()];
        }
    }
}
