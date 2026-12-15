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
package org.icepdf.fx.view;

import org.icepdf.core.pobjects.Document;
import org.icepdf.core.pobjects.UrlLoadOptions;
import org.icepdf.fx.testing.Fx;
import org.icepdf.test.http.RangeTestServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * GH-707: once a remote document's page shows, the view fetches the pages beside it, and turning to the next one
 * draws it without waiting on the network.
 */
class NeighbourPrefetchTest {

    /** A 3.5 MB, 40-page manual. */
    private static final Path FIXTURE = Paths.get("../../core/core-awt/src/test/resources/updater/DSCP73_om_en.pdf");

    private RangeTestServer server;
    private Document document;
    private PdfView view;

    @BeforeAll
    static void fx() {
        Fx.start();
    }

    @AfterEach
    void dispose() {
        if (view != null) Fx.run(() -> view.setDocument(null));
        if (document != null) document.dispose();
        if (server != null) server.close();
    }

    private void open(Document document) {
        view = Fx.call(() -> {
            PdfView v = new PdfView();
            Fx.scene(v, 800, 600);
            v.setViewMode(ViewMode.SINGLE_PAGE);
            v.setFitMode(FitMode.PAGE);
            v.setDocument(document);
            Fx.layout(v);
            return v;
        });
    }

    private PdfViewSkin skin() {
        return (PdfViewSkin) view.getSkin();
    }

    private void awaitDrawn() {
        Fx.waitFor("the page to draw", () -> {
            Fx.layout(view);
            return !view.isRendering();
        });
    }

    @DisplayName("the pages beside the one showing are fetched, and the next one turns to without a request")
    @Test
    void nextPageIsThere() throws Exception {
        assumeTrue(Files.exists(FIXTURE), "fixture not found");
        server = RangeTestServer.serving(Files.readAllBytes(FIXTURE));
        document = new Document();
        document.setUrl(server.uri("/doc.pdf").toURL(), UrlLoadOptions.defaults());
        open(document);
        // two from the end: the last page is then one fetched ahead, with nothing past it to fetch on turning to it
        int last = document.getNumberOfPages() - 1;
        Fx.run(() -> view.setCurrentPageIndex(last - 2));
        awaitDrawn();
        Fx.waitFor("the neighbours", () -> skin().neighbours().isIdle()
                && skin().neighbours().fetched().equals(Set.of(last - 3, last - 1, last)));
        assertFalse(document.isFullyLoaded());
        server.resetLog();
        Fx.run(() -> view.setCurrentPageIndex(last));
        awaitDrawn();
        Fx.settle();
        assertEquals(0, server.requestCount(), "the last page drew without waiting: " + server.ranges());
    }

    @DisplayName("a local document starts no fetching")
    @Test
    void localDocument() throws Exception {
        assumeTrue(Files.exists(FIXTURE), "fixture not found");
        document = new Document();
        document.setFile(FIXTURE.toString());
        open(document);
        awaitDrawn();
        Fx.settle();
        assertTrue(Fx.call(() -> skin().neighbours().isIdle()));
        assertEquals(Set.of(), Fx.call(() -> skin().neighbours().fetched()));
    }
}
