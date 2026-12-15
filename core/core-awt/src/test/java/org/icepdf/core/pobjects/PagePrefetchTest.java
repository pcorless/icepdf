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

import org.icepdf.core.io.source.HintTables;
import org.icepdf.core.util.GraphicsRenderingHints;
import org.icepdf.core.util.Library;
import org.icepdf.test.http.RangeTestServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GH-707: {@link PageTree#prefetchPage(int)} reads what a page draws with ahead of drawing it, a level of objects
 * at a time, each object whole, and nothing of the rest of the document.
 */
public class PagePrefetchTest {

    private static final String MANUAL = "/updater/DSCP73_om_en.pdf";
    private static final String MAGAZINE = "/updater/CineplexMagazine-2020.pdf";

    private RangeTestServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = PagePrefetchTest.class.getResourceAsStream(name)) {
            return in.readAllBytes();
        }
    }

    private Document remote(byte[] bytes, UrlLoadOptions options) throws Exception {
        if (server == null) {
            server = RangeTestServer.serving(bytes);
        } else {
            server.document(bytes);
        }
        Document document = new Document();
        document.setUrl(server.uri("/doc.pdf").toURL(), options);
        return document;
    }

    private static Document local(byte[] bytes) throws Exception {
        Document document = new Document();
        document.setByteArray(bytes, 0, bytes.length, "local.pdf");
        return document;
    }

    private static UrlLoadOptions smallBlocks() {
        return UrlLoadOptions.builder().chunkSize(4 * 1024).blockSize(1024).probeSize(256).build();
    }

    private static BufferedImage render(Document document, int page) throws InterruptedException {
        return (BufferedImage) document.getPageImage(page, GraphicsRenderingHints.PRINT, Page.BOUNDARY_CROPBOX,
                0f, 0.5f);
    }

    private static void assertSameImage(BufferedImage expected, BufferedImage actual, String what) {
        assertEquals(expected.getWidth(), actual.getWidth(), what);
        assertEquals(expected.getHeight(), actual.getHeight(), what);
        for (int y = 0; y < expected.getHeight(); y++) {
            for (int x = 0; x < expected.getWidth(); x++) {
                if (expected.getRGB(x, y) != actual.getRGB(x, y)) {
                    fail(what + ": pixel " + x + "," + y + " differs");
                }
            }
        }
    }

    @Test
    public void aPrefetchedPageDrawsWithoutWaiting() throws Exception {
        for (String name : new String[]{MANUAL, MAGAZINE}) {
            byte[] bytes = resource(name);
            Document local = local(bytes);
            Document remote = remote(bytes, UrlLoadOptions.defaults());
            try {
                int page = remote.getNumberOfPages() / 2;
                remote.getPageTree().getPage(page);
                server.resetLog();
                remote.getPageTree().prefetchPage(page);
                int prefetched = server.requestCount();
                assertTrue(prefetched > 0, name + ": the prefetch fetched something");
                List<FetchStats.Request> log = remote.getFetchStats().getRecentRequests();
                assertTrue(log.subList(log.size() - prefetched, log.size()).stream()
                                .allMatch(r -> r.getInitiator() == FetchStats.Initiator.PREFETCH),
                        name + ": logged as a prefetch");
                BufferedImage drawn = render(remote, page);
                assertEquals(prefetched, server.requestCount(),
                        name + ": drawing found everything it needed: " + server.ranges());
                assertSameImage(render(local, page), drawn, name + " page " + page);
            } finally {
                local.dispose();
                remote.dispose();
            }
            server.close();
            server = null;
        }
    }

    @Test
    public void thePrefetchStaysOnItsPage() throws Exception {
        byte[] bytes = resource(MANUAL);
        Document remote = remote(bytes, UrlLoadOptions.defaults());
        try {
            int page = remote.getNumberOfPages() / 2;
            remote.getPageTree().prefetchPage(page);
            long loaded = remote.getBytesLoaded();
            assertTrue(loaded < bytes.length / 4, "one page fetched " + loaded + " of " + bytes.length + " bytes");
            int before = server.requestCount();
            render(remote, page + 7);
            assertTrue(server.requestCount() > before, "another page's content wasn't fetched with it");
        } finally {
            remote.dispose();
        }
    }

    @Test
    public void eachLevelIsOneRoundOfRequests() throws Exception {
        byte[] bytes = resource(MAGAZINE);
        Document remote = remote(bytes, UrlLoadOptions.defaults());
        try {
            int page = remote.getNumberOfPages() / 2;
            remote.getPageTree().getPage(page);
            server.resetLog();
            server.delay(Duration.ofMillis(200));
            long start = System.nanoTime();
            remote.getPageTree().prefetchPage(page);
            long millis = (System.nanoTime() - start) / 1_000_000;
            int requests = server.requestCount();
            assertTrue(server.peakConcurrent() > 1, "requests went out together");
            // a few levels of up to four requests at once; one at a time it would be every request in turn
            assertTrue(millis < requests * 200L * 2 / 3, requests + " requests took " + millis + " ms");
        } finally {
            remote.dispose();
        }
    }

    @Test
    public void callersOfOnePageShareOneWalk() throws Exception {
        byte[] bytes = resource(MAGAZINE);
        Document remote = remote(bytes, UrlLoadOptions.defaults());
        ExecutorService callers = Executors.newFixedThreadPool(4);
        try {
            PageTree tree = remote.getPageTree();
            int page = remote.getNumberOfPages() / 2;
            tree.getPage(page);
            server.delay(Duration.ofMillis(100));
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> calls = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                calls.add(callers.submit(() -> {
                    go.await();
                    tree.prefetchPage(page);
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> call : calls) {
                call.get();
            }
            assertEquals(1, tree.pagePrefetchWalks.get(), "four callers, one walk");
            int requests = server.requestCount();
            tree.prefetchPage(page);
            assertEquals(1, tree.pagePrefetchWalks.get(), "a walked page isn't walked again");
            render(remote, page);
            assertEquals(requests, server.requestCount(), "each caller returned with the page fetched");
        } finally {
            callers.shutdownNow();
            remote.dispose();
        }
    }

    @Test
    public void aStoppedWalkIsTakenOver() throws Exception {
        byte[] bytes = resource(MAGAZINE);
        Document remote = remote(bytes, UrlLoadOptions.defaults());
        try {
            PageTree tree = remote.getPageTree();
            int page = remote.getNumberOfPages() / 2;
            tree.getPage(page);
            server.delay(Duration.ofMillis(200));
            Thread first = new Thread(() -> tree.prefetchPage(page));
            first.start();
            Thread.sleep(50);
            // as a viewer cancels the render of a page scrolled away from
            first.interrupt();
            tree.prefetchPage(page);
            first.join();
            assertEquals(2, tree.pagePrefetchWalks.get(), "the second caller walked what the first left");
            int requests = server.requestCount();
            render(remote, page);
            assertEquals(requests, server.requestCount(), "the page was fetched whole: " + server.ranges());
        } finally {
            remote.dispose();
        }
    }

    /**
     * A page whose graph loops, links to another page, and inherits its resources: only what it draws with comes.
     * Padding keeps the objects of interest out of the first chunk and the tail, which opening fetches.
     */
    @Test
    public void theWalkFollowsWhatThePageDrawsWithOnly() throws Exception {
        String content = "q 10 0 0 10 0 0 cm /Fm1 Do Q";
        String image = "x".repeat(10_000);
        String[] objects = {
                /* 1 */ "<< /Type /Catalog /Pages 2 0 R >>",
                /* 2 */ "<< /Type /Pages /Kids [3 0 R 10 0 R] /Count 2 /Resources << /XObject << /Fm1 6 0 R >> >> >>",
                /* 3 */ "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Contents 5 0 R /Annots [7 0 R] >>",
                /* 4 */ "<< /Length 12000 >>\nstream\n" + "p".repeat(12_000) + "\nendstream",
                /* 5 */ "<< /Length " + content.length() + " >>\nstream\n" + content + "\nendstream",
                /* 6 */ "<< /Type /XObject /Subtype /Form /BBox [0 0 1 1] /Resources << /XObject << /Me 6 0 R"
                        + " /Pic 8 0 R >> >> /Length 0 >>\nstream\n\nendstream",
                /* 7 */ "<< /Type /Annot /Subtype /Link /Rect [0 0 10 10] /P 3 0 R"
                        + " /A << /S /GoTo /D [10 0 R /Fit] >> /AP << /N 9 0 R >> >>",
                /* 8 */ "<< /Type /XObject /Subtype /Image /Width 100 /Height 100 /BitsPerComponent 8"
                        + " /ColorSpace /DeviceGray /Length 10000 >>\nstream\n" + image + "\nendstream",
                /* 9 */ "<< /Type /XObject /Subtype /Form /BBox [0 0 10 10] /Length 0 >>\nstream\n\nendstream",
                /* 10 */ "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Contents 11 0 R >>",
                /* 11 */ "<< /Length 10000 >>\nstream\n" + image + "\nendstream",
                /* 12 */ "<< /Length 100000 >>\nstream\n" + "p".repeat(100_000) + "\nendstream"};
        byte[] pdf = pdf(objects);
        Document remote = remote(pdf, smallBlocks());
        try {
            Set<Integer> opened = objectsRead(pdf);
            assertTrue(Collections.disjoint(opened, Arrays.asList(5, 6, 7, 8, 9, 11)),
                    "opening didn't bring the objects of interest: " + opened);
            remote.getPageTree().prefetchPage(0);
            Set<Integer> read = objectsRead(pdf);
            assertTrue(read.containsAll(Arrays.asList(5, 6, 7, 8, 9)),
                    "the content, the inherited form, the image it draws, the annotation and its appearance: "
                            + read + " " + server.ranges());
            assertFalse(read.contains(11), "not the content of the page the link goes to: " + read);
        } finally {
            remote.dispose();
        }
    }

    /** An object and its stream come in one request, the extent taken from the next object's start. */
    @Test
    public void aWholeObjectComesInOneRequest() throws Exception {
        String data = "y".repeat(50_000);
        String[] objects = {
                "<< /Type /Catalog /Pages 2 0 R >>",
                "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] >>",
                "<< /Length 50000 >>\nstream\n" + data + "\nendstream",
                "<< /Length 50000 >>\nstream\n" + data + "\nendstream",
                "<< /Length 100000 >>\nstream\n" + "p".repeat(100_000) + "\nendstream"};
        byte[] pdf = pdf(objects);
        Document remote = remote(pdf, smallBlocks());
        try {
            Library library = remote.getCatalog().getLibrary();
            server.resetLog();
            library.prefetchWholeObjects(List.of(new Reference(4, 0)));
            assertEquals(1, server.requestCount(), "one request: " + server.ranges());
            long[] bounds = server.requests().get(0).bounds(pdf.length);
            String text = new String(pdf, StandardCharsets.ISO_8859_1);
            // what opening didn't already bring, through to where the next object starts, and not much further
            assertTrue(bounds[1] + 1 >= text.indexOf("\n5 0 obj"), "to the next object: " + server.ranges());
            assertTrue(bounds[1] < text.indexOf("\n5 0 obj") + 4096, "and not much further: " + server.ranges());
            Object stream = library.getObject(new Reference(4, 0));
            assertTrue(stream instanceof Stream);
            assertEquals(1, server.requestCount(), "reading it fetched nothing more: " + server.ranges());
        } finally {
            remote.dispose();
        }
    }

    /**
     * A linearized file keeps what its first page draws with before /E: opening asks for the rest of it past the
     * first chunk at once, so the first page is drawn without finding its objects one at a time.
     */
    @Test
    public void openingALinearizedFileFetchesItsFirstPageSection() throws Exception {
        byte[] bytes = resource(MAGAZINE); // /E 110968, past the 64 KB first chunk
        Document local = local(bytes);
        Document remote = remote(bytes, UrlLoadOptions.defaults());
        try {
            remote.getPageTree().prefetchPage(0);
            BufferedImage drawn = render(remote, 0);
            RangeTestServer.Request section = server.requests().stream()
                    .filter(r -> r.getRange() != null && r.getRange().startsWith("bytes=65536-"))
                    .findFirst().orElse(null);
            assertNotNull(section, "the first page's section was asked for: " + server.ranges());
            assertTrue(section.bounds(bytes.length)[1] >= 110967, "through /E: " + section.getRange());
            assertTrue(server.requestCount() <= 4, "the first chunk, the tail, the section, little else: "
                    + server.ranges());
            assertSameImage(render(local, 0), drawn, "page 0");
        } finally {
            local.dispose();
            remote.dispose();
        }
    }

    @Test
    public void aFileUpdatedSinceItWasLinearizedIsLeftAlone() throws Exception {
        byte[] linearized = resource(MAGAZINE);
        // an incremental update changes the length, so /L no longer matches and the hints aren't trusted
        byte[] updated = Arrays.copyOf(linearized, linearized.length + 12);
        System.arraycopy("\n% updated\n".getBytes(StandardCharsets.ISO_8859_1), 0, updated, linearized.length, 11);
        Document remote = remote(updated, UrlLoadOptions.defaults());
        try {
            assertTrue(remote.getNumberOfPages() > 0);
            assertTrue(server.ranges().stream().noneMatch(r -> r.startsWith("bytes=65536-")),
                    "no first-page section fetched: " + server.ranges());
        } finally {
            remote.dispose();
        }
    }

    /**
     * A linearized file's hints say where a page's objects are, and the shared objects it uses: they're asked for
     * at once, a few requests in all, and are then there to read.
     */
    @Test
    public void theHintsBringThePageAndItsSharedObjectsAtOnce() throws Exception {
        byte[] bytes = resource(MANUAL);
        Document remote = remote(bytes, UrlLoadOptions.defaults());
        try {
            Library library = remote.getCatalog().getLibrary();
            HintTables hints = library.getHintTables();
            assertNotNull(hints);
            int page = 100;
            List<long[]> wanted = new ArrayList<>();
            wanted.add(new long[]{hints.getPageStart(page), hints.getPageLength(page)});
            Set<Integer> groups = new HashSet<>();
            for (int group : hints.getPageSharedGroups(page)) {
                if (hints.getGroupStart(group) >= 0 && groups.add(group)) {
                    wanted.add(new long[]{hints.getGroupStart(group), hints.getGroupLength(group)});
                }
            }
            assertTrue(wanted.size() > 3, "the page uses shared objects: " + wanted.size());
            server.resetLog();
            assertTrue(PagePrefetch.prefetchHinted(library, page));
            int requests = server.requestCount();
            assertTrue(requests > 0 && requests < wanted.size(), "close ranges share requests: " + requests
                    + " for " + wanted.size() + " ranges, " + server.ranges());
            server.resetLog();
            for (long[] range : wanted) {
                library.getDocumentSource().ensure(range[0], range[1]);
            }
            assertEquals(0, server.requestCount(), "all there: " + server.ranges());
            // the walk still finds what the hints leave out; after it, drawing waits on nothing
            remote.getPageTree().prefetchPage(page);
            server.resetLog();
            BufferedImage drawn = render(remote, page);
            assertEquals(0, server.requestCount(), "drawn without waiting: " + server.ranges());
            Document local = local(bytes);
            try {
                assertSameImage(render(local, page), drawn, "page " + page);
            } finally {
                local.dispose();
            }
        } finally {
            remote.dispose();
        }
    }

    @Test
    public void withoutHintsNothingIsFetchedByThem() throws Exception {
        Document plain = remote(pdf(new String[]{
                "<< /Type /Catalog /Pages 2 0 R >>",
                "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] >>"}), UrlLoadOptions.defaults());
        Document local = local(resource(MANUAL));
        try {
            assertNull(plain.getCatalog().getLibrary().getHintTables());
            assertFalse(PagePrefetch.prefetchHinted(plain.getCatalog().getLibrary(), 0), "not linearized");
            assertFalse(PagePrefetch.prefetchHinted(local.getCatalog().getLibrary(), 10), "nothing to fetch");
        } finally {
            plain.dispose();
            local.dispose();
        }
    }

    /**
     * Finding a page in a flat tree reads every kid before it, as a kid's page count isn't known until it's read:
     * those are asked for together rather than one after another.
     */
    @Test
    public void theKidsBeforeAPageAreAskedForTogether() throws Exception {
        int pages = 30;
        String[] objects = new String[pages + 2];
        objects[0] = "<< /Type /Catalog /Pages 2 0 R >>";
        StringBuilder kids = new StringBuilder();
        for (int i = 0; i < pages; i++) {
            kids.append(i + 3).append(" 0 R ");
            // each page a few blocks long, so each would be a request of its own
            objects[i + 2] = "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Pad ("
                    + "x".repeat(3000) + ") >>";
        }
        objects[1] = "<< /Type /Pages /Kids [" + kids + "] /Count " + pages + " >>";
        byte[] pdf = pdf(objects);
        Document remote = remote(pdf, smallBlocks());
        try {
            assertEquals(pages, remote.getNumberOfPages());
            server.resetLog();
            assertNotNull(remote.getPageTree().getPage(25));
            assertTrue(server.requestCount() <= 3, "the kids came together: " + server.ranges());
        } finally {
            remote.dispose();
        }
    }

    @Test
    public void aLocalDocumentIsLeftAlone() throws Exception {
        Document local = local(resource(MANUAL));
        try {
            local.getPageTree().prefetchPage(3);
            local.getPageTree().prefetchPage(-1);
            local.getPageTree().prefetchPage(100_000);
            assertNull(local.getFetchStats());
        } finally {
            local.dispose();
        }
    }

    @Test
    public void aPageOutOfRangeIsIgnored() throws Exception {
        Document remote = remote(resource(MANUAL), UrlLoadOptions.defaults());
        try {
            server.resetLog();
            remote.getPageTree().prefetchPage(100_000);
            remote.getPageTree().prefetchPage(-1);
            assertTrue(server.requestCount() <= 2, "at most the page tree's top: " + server.ranges());
        } finally {
            remote.dispose();
        }
    }

    @Test
    public void collectSkipsWhatLeadsAway() {
        DictionaryEntries entries = new DictionaryEntries();
        entries.put(new Name("Contents"), new Reference(4, 0));
        entries.put(new Name("Parent"), new Reference(2, 0));
        entries.put(new Name("A"), new Reference(20, 0));
        DictionaryEntries resources = new DictionaryEntries();
        resources.put(new Name("Font"), List.of(new Reference(5, 0), new Reference(4, 0)));
        entries.put(new Name("Resources"), resources);
        List<Reference> found = new ArrayList<>();
        PagePrefetch.collect(entries, found, new HashSet<>());
        assertEquals(List.of(new Reference(4, 0), new Reference(5, 0)), found, "each once, none of the skipped");
    }

    /** The objects the server sent the end of, by number: an object whose "endobj" was in a range served. */
    private Set<Integer> objectsRead(byte[] pdf) {
        String text = new String(pdf, StandardCharsets.ISO_8859_1);
        Set<Integer> read = new HashSet<>();
        for (RangeTestServer.Request request : server.requests()) {
            long[] bounds = request.bounds(pdf.length);
            if (bounds == null) {
                continue;
            }
            for (int n = 1; n <= 20; n++) {
                int at = text.indexOf("\n" + n + " 0 obj");
                int end = at < 0 ? -1 : text.indexOf("endobj", at);
                if (end > 0 && bounds[0] <= end && end <= bounds[1]) {
                    read.add(n);
                }
            }
        }
        return read;
    }

    private static byte[] pdf(String[] objects) {
        StringBuilder pdf = new StringBuilder("%PDF-1.7\n");
        List<Integer> offsets = new ArrayList<>();
        for (int i = 0; i < objects.length; i++) {
            offsets.add(pdf.length());
            pdf.append(i + 1).append(" 0 obj\n").append(objects[i]).append("\nendobj\n");
        }
        int xref = pdf.length();
        pdf.append("xref\n0 ").append(objects.length + 1).append("\n0000000000 65535 f \n");
        for (int offset : offsets) {
            pdf.append(String.format("%010d 00000 n \n", offset));
        }
        pdf.append("trailer\n<< /Size ").append(objects.length + 1).append(" /Root 1 0 R >>\nstartxref\n")
                .append(xref).append("\n%%EOF\n");
        return pdf.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /**
     * Not a check: times drawing pages with and without the prefetch, over a link of several latencies. Run by
     * hand; the numbers are in the pull request.
     */
    @Disabled("a measurement, run by hand")
    @Test
    public void measure() throws Exception {
        for (String name : new String[]{MANUAL, MAGAZINE}) {
            byte[] bytes = resource(name);
            Document warm = local(bytes);
            for (int i = 0; i < Math.min(8, warm.getNumberOfPages()); i++) {
                render(warm, i);
            }
            int pages = warm.getNumberOfPages();
            warm.dispose();
            for (long latency : new long[]{30, 100, 300}) {
                server = RangeTestServer.serving(bytes).delay(Duration.ofMillis(latency));
                long plainMs = 0;
                long aheadMs = 0;
                int plainRequests = 0;
                int aheadRequests = 0;
                for (int k = 1; k <= 6; k++) {
                    int page = Math.min(pages - 1, k * pages / 6);
                    Document plain = remote(bytes, UrlLoadOptions.defaults());
                    plain.getPageTree().getPage(page);
                    int r0 = server.requestCount();
                    long t0 = System.nanoTime();
                    render(plain, page);
                    plainMs += (System.nanoTime() - t0) / 1_000_000;
                    plainRequests += server.requestCount() - r0;
                    plain.dispose();

                    Document ahead = remote(bytes, UrlLoadOptions.defaults());
                    ahead.getPageTree().getPage(page);
                    int r1 = server.requestCount();
                    long t1 = System.nanoTime();
                    ahead.getPageTree().prefetchPage(page);
                    render(ahead, page);
                    aheadMs += (System.nanoTime() - t1) / 1_000_000;
                    aheadRequests += server.requestCount() - r1;
                    ahead.dispose();
                }
                System.out.printf("%s @%d ms, 6 pages: plain %d ms %d requests | prefetch + draw %d ms %d requests%n",
                        name, latency, plainMs, plainRequests, aheadMs, aheadRequests);
                server.close();
                server = null;
            }
        }
    }
}
