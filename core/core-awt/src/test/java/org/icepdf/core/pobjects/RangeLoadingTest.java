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

import org.icepdf.core.util.GraphicsRenderingHints;
import org.icepdf.core.util.updater.WriteMode;
import org.icepdf.test.http.RangeTestServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.Authenticator;
import java.net.PasswordAuthentication;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GH-662: a document opened over HTTP range requests renders and saves exactly as the same bytes opened locally,
 * fetching only what it reads; a server that can't serve ranges sends the whole document instead.
 */
public class RangeLoadingTest {

    private RangeTestServer server;

    @BeforeEach
    void start() throws IOException {
        server = RangeTestServer.serving(new byte[0]);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private URL url() throws IOException {
        return server.uri("/doc.pdf").toURL();
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = RangeLoadingTest.class.getResourceAsStream(name)) {
            return in.readAllBytes();
        }
    }

    private static Document local(byte[] bytes) throws Exception {
        Document document = new Document();
        document.setByteArray(bytes, 0, bytes.length, "local.pdf");
        return document;
    }

    private Document remote(UrlLoadOptions options) throws Exception {
        Document document = new Document();
        document.setUrl(url(), options);
        return document;
    }

    private static UrlLoadOptions chunks(int size) {
        return UrlLoadOptions.builder().chunkSize(size).build();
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

    private void assertRendersAsLocal(byte[] bytes, UrlLoadOptions options, int pages) throws Exception {
        server.document(bytes);
        Document local = local(bytes);
        Document remote = remote(options);
        try {
            assertEquals(local.getNumberOfPages(), remote.getNumberOfPages());
            for (int page = 0; page < Math.min(pages, local.getNumberOfPages()); page++) {
                assertSameImage(render(local, page), render(remote, page), "page " + page);
            }
        } finally {
            local.dispose();
            remote.dispose();
        }
    }

    @Test
    public void thePageRendersAsLocalFromAFractionOfTheFile() throws Exception {
        byte[] bytes = resource("/updater/DSCP73_om_en.pdf");
        server.document(bytes);
        Document local = local(bytes);
        Document remote = remote(chunks(16 * 1024));
        try {
            assertSameImage(render(local, 0), render(remote, 0), "page 0");
            long fetched = server.bytesServed();
            assertTrue(fetched < bytes.length / 4,
                    "page 1 took " + fetched + " of " + bytes.length + " bytes");
            // a page later in the book brings its own objects, not the rest of the file
            int last = local.getNumberOfPages() - 1;
            assertSameImage(render(local, last), render(remote, last), "page " + last);
            assertTrue(server.bytesServed() < bytes.length / 2, server.bytesServed() + " of " + bytes.length);
        } finally {
            local.dispose();
            remote.dispose();
        }
    }

    @Test
    public void prefetchedPagesHaveTheirSizesFromAFewPercentOfTheFile() throws Exception {
        // a linearized manual: each page's dictionary sits beside its content, 132 of them across the file
        byte[] bytes = resource("/updater/DSCP73_om_en.pdf");
        server.document(bytes);
        Document local = local(bytes);
        Document remote = remote(UrlLoadOptions.defaults());
        try {
            long beforePrefetch = server.requestCount();
            remote.getPageTree().prefetchPages();
            long prefetchRequests = server.requestCount() - beforePrefetch;
            long afterPrefetch = server.requestCount();
            for (int page = 0; page < local.getNumberOfPages(); page++) {
                PDimension expected = local.getPageTree().getPage(page).getSize(Page.BOUNDARY_CROPBOX, 0f, 1f);
                PDimension actual = remote.getPageTree().getPage(page).getSize(Page.BOUNDARY_CROPBOX, 0f, 1f);
                assertEquals(expected.getWidth(), actual.getWidth(), "page " + page);
                assertEquals(expected.getHeight(), actual.getHeight(), "page " + page);
            }
            assertTrue(prefetchRequests > 1, prefetchRequests + " prefetch requests");
            assertTrue(server.requestCount() - afterPrefetch <= 2,
                    "the sizes waited on " + (server.requestCount() - afterPrefetch) + " requests after the prefetch");
            assertTrue(server.bytesServed() < bytes.length / 5, server.bytesServed() + " of " + bytes.length);
            assertTrue(server.peakConcurrent() <= 4, "at most 4 requests out at once, not " + server.peakConcurrent());
            assertSameImage(render(local, 0), render(remote, 0), "page 0");
        } finally {
            local.dispose();
            remote.dispose();
        }
    }

    @Test
    public void aBusyServerIsWaitedFor() throws Exception {
        server.busy(2);
        byte[] bytes = resource("/updater/DSCP73_om_en.pdf");
        server.document(bytes);
        Document local = local(bytes);
        Document remote = remote(UrlLoadOptions.defaults());
        try {
            assertSameImage(render(local, 0), render(remote, 0), "page 0");
            assertEquals(0, server.busyLeft(), "the busy answers were all given");
            FetchStats stats = remote.getFetchStats();
            assertEquals(2, stats.getRetries());
            assertEquals(0, stats.getFailures());
            assertTrue(stats.getRecentRequests().stream().anyMatch(r -> r.getRetries() > 0 && r.getStatus() == 206));
            assertEquals(FetchStats.Initiator.OPEN, stats.getRecentRequests().get(0).getInitiator());
            assertEquals(server.requestCount(), stats.getRequestCount() + stats.getRetries(),
                    "every request the server saw is in the log, retries as retries");
            assertNull(local.getFetchStats(), "a local document has none");
        } finally {
            local.dispose();
            remote.dispose();
        }
    }

    @Test
    public void aThrottleSlowsTheFetch() throws Exception {
        byte[] bytes = resource("/updater/DSCP73_om_en.pdf");
        server.document(bytes);
        long started = System.nanoTime();
        Document remote = remote(UrlLoadOptions.builder()
                .throttle(new NetworkThrottle(Duration.ofMillis(100), 0)).build());
        try {
            render(remote, 0);
            long millis = (System.nanoTime() - started) / 1_000_000;
            long requestsMade = remote.getFetchStats().getRequestCount();
            // each request waits 100 ms; at most four at once
            assertTrue(millis >= 100 * requestsMade / 4, millis + " ms for " + requestsMade + " requests");
        } finally {
            remote.dispose();
        }
    }

    @Test
    public void savingFetchesTheRestAndWritesTheSameBytes() throws Exception {
        byte[] bytes = resource("/updater/R&D-05-Carbon.pdf");
        server.document(bytes);
        Document local = local(bytes);
        Document remote = remote(chunks(4 * 1024));
        try {
            ByteArrayOutputStream expected = new ByteArrayOutputStream();
            ByteArrayOutputStream actual = new ByteArrayOutputStream();
            local.writeToOutputStream(expected, WriteMode.INCREMENT_UPDATE);
            remote.writeToOutputStream(actual, WriteMode.INCREMENT_UPDATE);
            assertArrayEquals(expected.toByteArray(), actual.toByteArray());
        } finally {
            local.dispose();
            remote.dispose();
        }
    }

    @Test
    public void anEncryptedDocument() throws Exception {
        assertRendersAsLocal(resource("/updater/encrypted-aes-v2.pdf"), chunks(4 * 1024), 3);
    }

    @Test
    public void junkBeforeTheHeader() throws Exception {
        byte[] pdf = resource("/updater/R&D-05-Carbon.pdf");
        byte[] junk = "HTTP/1.1 junk that some servers prepend\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        byte[] bytes = Arrays.copyOf(junk, junk.length + pdf.length);
        System.arraycopy(pdf, 0, bytes, junk.length, pdf.length);
        assertRendersAsLocal(bytes, chunks(2 * 1024), 2);
    }

    @Test
    public void aBrokenCrossReferenceFetchesEverythingAndStillOpens() throws Exception {
        byte[] bytes = resource("/updater/R&D-05-Carbon.pdf");
        String text = new String(bytes, StandardCharsets.ISO_8859_1);
        int startxref = text.lastIndexOf("startxref");
        // point startxref at nothing: the index is rebuilt by scanning the whole file
        byte[] broken = (text.substring(0, startxref) + "startxref\n7\n%%EOF\n").getBytes(StandardCharsets.ISO_8859_1);
        assertRendersAsLocal(broken, chunks(4 * 1024), 2);
        assertTrue(server.bytesServed() >= broken.length);
    }

    @Test
    public void aServerWithoutRangesSendsTheWholeDocument() throws Exception {
        server.mode(RangeTestServer.Mode.NO_RANGES);
        assertRendersAsLocal(resource("/updater/R&D-05-Carbon.pdf"), chunks(4 * 1024), 2);
        // the tail, asked for alongside, is refused as soon as its answer turns out to be the document too
        assertTrue(server.requestCount() <= 2, "the first answer was the document, " + server.requestCount() + " requests");
    }

    /**
     * GH-723: the end of the file, which the parser reads next, is asked for alongside the first chunk rather
     * than after it, saving a round trip on every document.
     */
    @Test
    public void theTailIsAskedForAlongsideTheFirstChunk() throws Exception {
        byte[] bytes = resource("/updater/DSCP73_om_en.pdf");
        server.document(bytes);
        server.delay(Duration.ofMillis(300));
        Document local = local(bytes);
        Document remote = remote(UrlLoadOptions.defaults());
        try {
            assertEquals("bytes=0-65535", server.ranges().stream().filter(r -> r.startsWith("bytes=0-")).findFirst()
                    .orElse(null), "the first chunk: " + server.ranges());
            assertTrue(server.ranges().stream().anyMatch(r -> r.startsWith("bytes=-")), "a suffix range: " + server.ranges());
            assertEquals(2, server.peakConcurrent(), "the two were out at once");
            // the end of the file the parser reads on opening came with the suffix range, not after the first chunk
            long tailStart = bytes.length - 64 * 1024;
            assertTrue(server.ranges().stream().filter(r -> !r.startsWith("bytes=-"))
                            .allMatch(r -> RangeTestServer.parseRange(r, bytes.length)[1] < tailStart),
                    "nothing in the last 64 KB asked for again: " + server.ranges());
            List<FetchStats.Request> log = remote.getFetchStats().getRecentRequests();
            assertTrue(log.subList(0, 2).stream()
                    .allMatch(r -> r.getInitiator() == FetchStats.Initiator.OPEN && r.getStatus() == 206), "" + log);
            assertEquals(bytes.length, log.get(1).getFrom() + log.get(1).getLength(), "the tail is logged");
            server.delay(Duration.ZERO);
            assertSameImage(render(local, 0), render(remote, 0), "page 0");
        } finally {
            local.dispose();
            remote.dispose();
        }
    }

    @Test
    public void aFailedTailIsFetchedLaterAsBefore() throws Exception {
        byte[] bytes = resource("/updater/DSCP73_om_en.pdf");
        server.document(bytes).failAt(bytes.length - 1, 1); // the tail, asked for first
        Document local = local(bytes);
        Document remote = remote(UrlLoadOptions.defaults());
        try {
            assertTrue(server.ranges().stream().anyMatch(r -> r.startsWith("bytes=-")), "the tail was asked for");
            assertTrue(remote.getFetchStats().getRecentRequests().stream()
                    .anyMatch(r -> r.getFrom() > 0 && r.getInitiator() == FetchStats.Initiator.OPEN),
                    "the end of the file was then read as before");
            assertSameImage(render(local, 0), render(remote, 0), "page 0");
        } finally {
            local.dispose();
            remote.dispose();
        }
    }

    @Test
    public void aCompressedAnswerIsNeverTakenForRanges() throws Exception {
        server.mode(RangeTestServer.Mode.GZIP);
        byte[] bytes = resource("/updater/R&D-05-Carbon.pdf");
        server.document(bytes);
        // the client asked for identity and got gzip anyway: it can't address that by byte range, so it asks
        // again for the whole thing, which the JDK client doesn't unzip either. Opening must fail cleanly or
        // succeed; it must not render garbage from misplaced ranges.
        Document remote = new Document();
        try {
            remote.setUrl(url(), chunks(4 * 1024));
            fail("a gzip body isn't a PDF");
        } catch (IOException expected) {
            // not a PDF
        } finally {
            remote.dispose();
        }
    }

    @Test
    public void requestHeadersGoWithEveryRequest() throws Exception {
        server.requireAuthorization("Bearer 662");
        byte[] bytes = resource("/updater/R&D-05-Carbon.pdf");
        assertRendersAsLocal(bytes, UrlLoadOptions.builder().chunkSize(2 * 1024)
                .header("Authorization", "Bearer 662").build(), 2);
        assertTrue(server.requestCount() > 1, "ranges were requested");
        Document denied = new Document();
        try {
            assertThrows(IOException.class, () -> denied.setUrl(url(), chunks(2 * 1024)));
        } finally {
            denied.dispose();
        }
    }

    @Test
    public void aCrossReferenceThatDidNotArriveFailsTheOpenAndFetchesNothingMore() throws Exception {
        // padding before startxref puts the cross-reference it points at out of the reach of the tail fetched at open
        byte[] original = resource("/updater/R&D-05-Carbon.pdf");
        String text = new String(original, StandardCharsets.ISO_8859_1);
        int startxref = text.lastIndexOf("startxref");
        long xref = Long.parseLong(text.substring(startxref + 9).trim().split("\\s+")[0]);
        byte[] bytes = (text.substring(0, startxref) + "%" + "x".repeat(100_000) + "\nstartxref\n" + xref
                + "\n%%EOF\n").getBytes(StandardCharsets.ISO_8859_1);
        server.document(bytes);
        server.failAt(xref, 1);
        // the bytes not arriving isn't a damaged file: no rebuild, which would fetch the whole document
        assertThrows(IOException.class, () -> remote(chunks(4 * 1024)));
        assertTrue(server.bytesServed() < bytes.length / 2, server.bytesServed() + " of " + bytes.length);
        // the failure was the network's: the next open succeeds
        assertRendersAsLocal(bytes, chunks(4 * 1024), 1);
    }

    @Test
    public void prefetchingAPageTreeWithACycleEnds() throws Exception {
        // the second Pages node lists the root as its kid; padding keeps the document from arriving whole at open
        List<String> objects = new ArrayList<>();
        objects.add("<< /Type /Catalog /Pages 2 0 R >>");
        objects.add("<< /Type /Pages /Kids [3 0 R 5 0 R 5 0 R] /Count 1 >>");
        objects.add("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Contents 4 0 R >>");
        objects.add("<< /Length 0 >>\nstream\n\nendstream");
        objects.add("<< /Type /Pages /Parent 2 0 R /Kids [2 0 R] /Count 0 >>");
        StringBuilder pdf = new StringBuilder("%PDF-1.7\n%").append("x".repeat(200_000)).append('\n');
        List<Integer> offsets = new ArrayList<>();
        for (int i = 0; i < objects.size(); i++) {
            offsets.add(pdf.length());
            pdf.append(i + 1).append(" 0 obj\n").append(objects.get(i)).append("\nendobj\n");
        }
        int xref = pdf.length();
        pdf.append("xref\n0 ").append(objects.size() + 1).append("\n0000000000 65535 f \n");
        for (int offset : offsets) {
            pdf.append(String.format("%010d 00000 n \n", offset));
        }
        pdf.append("trailer\n<< /Size ").append(objects.size() + 1).append(" /Root 1 0 R >>\nstartxref\n")
                .append(xref).append("\n%%EOF\n");
        server.document(pdf.toString().getBytes(StandardCharsets.ISO_8859_1));
        Document remote = remote(chunks(4 * 1024));
        try {
            assertFalse(remote.isFullyLoaded());
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> remote.getPageTree().prefetchPages());
        } finally {
            remote.dispose();
        }
    }

    @Test
    public void theOldSetUrlDownloadsTheWholeDocumentFirst() throws Exception {
        byte[] bytes = resource("/updater/R&D-05-Carbon.pdf");
        server.document(bytes);
        Document local = local(bytes);
        Document remote = new Document();
        try {
            remote.setUrl(url());
            assertTrue(remote.isFullyLoaded(), "loaded whole, as in 8.0");
            assertEquals(1, server.requestCount());
            assertEquals(0, server.rangeRequestCount(), "no ranges asked for");
            assertEquals(bytes.length, server.bytesServed());
            assertSameImage(render(local, 0), render(remote, 0), "page 0");
        } finally {
            local.dispose();
            remote.dispose();
        }
    }

    @Test
    public void theOldSetUrlAnswersAChallengeWithTheDefaultAuthenticator() throws Exception {
        // read through a URLConnection, as in 8.0, so the JVM's default Authenticator answers
        byte[] bytes = resource("/updater/R&D-05-Carbon.pdf");
        server.document(bytes);
        server.requireAuthorization("Basic " + Base64.getEncoder().encodeToString(
                "user:662".getBytes(StandardCharsets.ISO_8859_1)));
        Authenticator previous = Authenticator.getDefault();
        Authenticator.setDefault(new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication("user", "662".toCharArray());
            }
        });
        Document remote = new Document();
        try {
            remote.setUrl(url());
            assertTrue(remote.getNumberOfPages() > 0);
            assertTrue(server.requestCount() > 1, "challenged, then answered");
        } finally {
            Authenticator.setDefault(previous);
            remote.dispose();
        }
    }

    @Test
    public void theOldSetUrlStillReadsAFileUrl() throws Exception {
        byte[] bytes = resource("/updater/R&D-05-Carbon.pdf");
        Path file = Files.createTempFile("gh662", ".pdf");
        Document remote = new Document();
        try {
            Files.write(file, bytes);
            remote.setUrl(file.toUri().toURL());
            assertTrue(remote.getNumberOfPages() > 0);
            assertEquals(0, server.requestCount());
        } finally {
            remote.dispose();
            Files.deleteIfExists(file);
        }
    }

    @Test
    public void rangeRequestsOffDownloadsFirst() throws Exception {
        byte[] bytes = resource("/updater/R&D-05-Carbon.pdf");
        assertRendersAsLocal(bytes, UrlLoadOptions.builder().rangeRequests(false).build(), 1);
        assertEquals(1, server.requestCount());
        assertEquals(bytes.length, server.bytesServed());
    }

    @Test
    public void wrongBigLengthIsNotFetched() throws Exception {
        // The page's content stream says /Length 600000 but holds a few bytes; 700 KB of another object follow.
        // Fetching by the /Length would pull most of the file for one small stream.
        String content = "0 0 1 rg 0 0 50 50 re f";
        StringBuilder pdf = new StringBuilder("%PDF-1.7\n");
        List<Integer> offsets = new ArrayList<>();
        String[] objects = {
                "<< /Type /Catalog /Pages 2 0 R >>",
                "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] /Contents 4 0 R >>",
                "<< /Length 600000 >>\nstream\n" + content + "\nendstream",
                "<< /Length 700000 >>\nstream\n" + "x".repeat(700_000) + "\nendstream"};
        for (int i = 0; i < objects.length; i++) {
            offsets.add(pdf.length());
            pdf.append(i + 1).append(" 0 obj\n").append(objects[i]).append("\nendobj\n");
        }
        int xref = pdf.length();
        pdf.append("xref\n0 ").append(objects.length + 1).append("\n0000000000 65535 f \n");
        for (int offset : offsets) pdf.append(String.format("%010d 00000 n \n", offset));
        pdf.append("trailer\n<< /Size ").append(objects.length + 1).append(" /Root 1 0 R >>\nstartxref\n")
                .append(xref).append("\n%%EOF\n");
        byte[] served = pdf.toString().getBytes(StandardCharsets.ISO_8859_1);
        server.document(served);

        Document document = remote(chunks(16 * 1024));
        try {
            Page page = document.getPageTree().getPage(0);
            page.init();
            assertTrue(page.getShapes().getShapes().size() > 0, "the content is still read");
            long loaded = document.getBytesLoaded();
            assertTrue(loaded < served.length / 3,
                    "fetched " + loaded + " of " + served.length + " bytes for one small stream");
        } finally {
            document.dispose();
        }
    }
}
