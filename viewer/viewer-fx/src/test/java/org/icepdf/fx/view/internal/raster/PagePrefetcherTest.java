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
import org.icepdf.core.pobjects.Page;
import org.icepdf.core.util.GraphicsRenderingHints;
import org.icepdf.core.pobjects.UrlLoadOptions;
import org.icepdf.test.http.RangeTestServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * GH-707: the pages beside the one showing are fetched ahead, a page at a time, for a remote document only.
 */
class PagePrefetcherTest {

    /** A 3.5 MB, 40-page manual. */
    private static final Path FIXTURE = Paths.get("../../core/core-awt/src/test/resources/updater/DSCP73_om_en.pdf");

    private final PagePrefetcher prefetcher = new PagePrefetcher();
    private RangeTestServer server;
    private Document document;

    @AfterEach
    void dispose() {
        prefetcher.dispose();
        if (document != null) document.dispose();
        if (server != null) server.close();
    }

    private Document remote() throws Exception {
        assumeTrue(Files.exists(FIXTURE), "fixture not found");
        server = RangeTestServer.serving(Files.readAllBytes(FIXTURE));
        document = new Document();
        document.setUrl(server.uri("/doc.pdf").toURL(), UrlLoadOptions.defaults());
        return document;
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) fail("timed out waiting for " + what);
            Thread.sleep(10);
        }
    }

    @DisplayName("the next pages come first, then the one before; those showing are passed over, and the ends are kept to")
    @Test
    void neighbours() {
        assertEquals(List.of(6, 7, 4), PagePrefetcher.neighbours(5, 20, false, Set.of(5)));
        assertEquals(List.of(7, 8, 4), PagePrefetcher.neighbours(5, 20, false, Set.of(5, 6)));
        assertEquals(List.of(1, 2), PagePrefetcher.neighbours(0, 20, false, Set.of(0)));
        assertEquals(List.of(18), PagePrefetcher.neighbours(19, 20, false, Set.of(19)));
        // facing: a step is a spread
        assertEquals(List.of(6, 7, 8, 9, 3, 2), PagePrefetcher.neighbours(5, 20, true, Set.of(4, 5)));
        assertEquals(List.of(), PagePrefetcher.neighbours(0, 1, false, Set.of(0)));
    }

    @DisplayName("a page asked for is fetched, and then draws without a request")
    @Test
    void fetchesAhead() throws Exception {
        Document doc = remote();
        doc.getPageTree().getPage(0);
        prefetcher.setDocument(doc);
        prefetcher.want(List.of(5, 6));
        await("the prefetch", () -> prefetcher.fetched().containsAll(Set.of(5, 6)));
        server.resetLog();
        for (int page : new int[]{5, 6}) {
            doc.getPageImage(page, GraphicsRenderingHints.SCREEN, Page.BOUNDARY_CROPBOX, 0f, 0.5f);
        }
        assertEquals(0, server.requestCount(), "drawn without waiting: " + server.ranges());
        assertTrue(prefetcher.isIdle());
    }

    @DisplayName("a page no longer wanted is dropped from the queue")
    @Test
    void dropsWhatIsNoLongerWanted() throws Exception {
        Document doc = remote();
        doc.getPageTree().getPage(0);
        server.delay(Duration.ofMillis(150));
        prefetcher.setDocument(doc);
        prefetcher.want(List.of(10, 20, 30));
        prefetcher.want(List.of(10));
        await("the first page's prefetch", prefetcher::isIdle);
        assertEquals(Set.of(10), prefetcher.fetched());
    }

    @DisplayName("a document that is all there is left alone")
    @Test
    void localIsLeftAlone() throws Exception {
        assumeTrue(Files.exists(FIXTURE), "fixture not found");
        document = new Document();
        document.setFile(FIXTURE.toString());
        prefetcher.setDocument(document);
        prefetcher.want(List.of(1, 2));
        assertTrue(prefetcher.isIdle(), "nothing queued");
        assertEquals(Set.of(), prefetcher.fetched());
    }

    @DisplayName("switching documents drops what was asked for the last one")
    @Test
    void switchingDocumentsForgets() throws Exception {
        Document doc = remote();
        prefetcher.setDocument(doc);
        prefetcher.want(List.of(1));
        await("the prefetch", () -> prefetcher.fetched().contains(1));
        prefetcher.setDocument(null);
        assertEquals(Set.of(), prefetcher.fetched());
        prefetcher.want(List.of(2));
        assertTrue(prefetcher.isIdle());
    }
}
