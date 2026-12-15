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
package org.icepdf.test.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GH-725: the range server answers ranges as a real server does, and logs what it was asked.
 */
public class RangeTestServerTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private RangeTestServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    private static byte[] bytes(int n) {
        byte[] data = new byte[n];
        for (int i = 0; i < n; i++) {
            data[i] = (byte) (i * 31 + 7);
        }
        return data;
    }

    private HttpResponse<byte[]> get(URI uri, String range) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(TIMEOUT).GET();
        if (range != null) {
            builder.header("Range", range);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    public void theThreeKindsOfRangeAreAnswered() throws Exception {
        byte[] data = bytes(10_000);
        server = RangeTestServer.serving(data);
        URI uri = server.uri("/doc.pdf");

        HttpResponse<byte[]> closed = get(uri, "bytes=100-199");
        assertEquals(206, closed.statusCode());
        assertEquals("bytes 100-199/10000", closed.headers().firstValue("Content-Range").orElse(null));
        assertArrayEquals(Arrays.copyOfRange(data, 100, 200), closed.body());

        HttpResponse<byte[]> open = get(uri, "bytes=9900-");
        assertEquals("bytes 9900-9999/10000", open.headers().firstValue("Content-Range").orElse(null));
        assertArrayEquals(Arrays.copyOfRange(data, 9900, 10_000), open.body());

        HttpResponse<byte[]> suffix = get(uri, "bytes=-300");
        assertEquals("bytes 9700-9999/10000", suffix.headers().firstValue("Content-Range").orElse(null));
        assertArrayEquals(Arrays.copyOfRange(data, 9700, 10_000), suffix.body());

        HttpResponse<byte[]> longer = get(uri, "bytes=-20000");
        assertEquals("bytes 0-9999/10000", longer.headers().firstValue("Content-Range").orElse(null),
                "a suffix longer than the document is all of it");

        HttpResponse<byte[]> clipped = get(uri, "bytes=9990-20000");
        assertEquals("bytes 9990-9999/10000", clipped.headers().firstValue("Content-Range").orElse(null));
    }

    @Test
    public void aRangePastTheEndIs416AndSeveralRangesGetTheDocument() throws Exception {
        byte[] data = bytes(1000);
        server = RangeTestServer.serving(data);
        URI uri = server.uri("/doc.pdf");
        HttpResponse<byte[]> past = get(uri, "bytes=1000-1100");
        assertEquals(416, past.statusCode());
        assertEquals("bytes */1000", past.headers().firstValue("Content-Range").orElse(null));
        HttpResponse<byte[]> several = get(uri, "bytes=0-9,20-29");
        assertEquals(200, several.statusCode());
        assertArrayEquals(data, several.body());
        HttpResponse<byte[]> plain = get(uri, null);
        assertEquals(200, plain.statusCode());
        assertEquals("bytes", plain.headers().firstValue("Accept-Ranges").orElse(null));
    }

    @Test
    public void theLogSaysWhatWasAskedAndHowManyWereOutAtOnce() throws Exception {
        server = RangeTestServer.serving(bytes(10_000)).delay(Duration.ofMillis(300));
        URI uri = server.uri("/doc.pdf");
        HttpRequest first = HttpRequest.newBuilder(uri).timeout(TIMEOUT).header("Range", "bytes=0-999").build();
        HttpRequest tail = HttpRequest.newBuilder(uri).timeout(TIMEOUT).header("Range", "bytes=-500").build();
        CompletableFuture<HttpResponse<byte[]>> a = client.sendAsync(first, HttpResponse.BodyHandlers.ofByteArray());
        CompletableFuture<HttpResponse<byte[]>> b = client.sendAsync(tail, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, a.get().statusCode());
        assertEquals(206, b.get().statusCode());
        assertEquals(2, server.peakConcurrent(), "the delay keeps both out at once");
        assertEquals(2, server.rangeRequestCount());
        assertTrue(server.ranges().containsAll(List.of("bytes=0-999", "bytes=-500")));
        RangeTestServer.Request suffix = server.requests().stream().filter(RangeTestServer.Request::isSuffix)
                .findFirst().orElseThrow();
        assertEquals(500, suffix.getBytes());
        assertArrayEquals(new long[]{9500, 9999}, suffix.bounds(10_000));
        assertEquals(1500, server.bytesServed());
        server.resetLog();
        assertEquals(0, server.requestCount());
    }

    @Test
    public void busyAnswersSpareTheOpeningRequests() throws Exception {
        server = RangeTestServer.serving(bytes(10_000)).busy(1);
        URI uri = server.uri("/doc.pdf");
        assertEquals(206, get(uri, "bytes=0-99").statusCode(), "the first chunk");
        assertEquals(206, get(uri, "bytes=-100").statusCode(), "the tail");
        HttpResponse<byte[]> busy = get(uri, "bytes=500-599");
        assertEquals(503, busy.statusCode());
        assertEquals("0", busy.headers().firstValue("Retry-After").orElse(null));
        assertEquals(0, server.busyLeft());
        assertEquals(206, get(uri, "bytes=500-599").statusCode());
    }

    @Test
    public void failuresAtAnOffsetAuthorizationAndModes() throws Exception {
        byte[] data = bytes(10_000);
        server = RangeTestServer.serving(data).failAt(5000, 1);
        URI uri = server.uri("/doc.pdf");
        assertEquals(206, get(uri, "bytes=0-99").statusCode());
        assertEquals(500, get(uri, "bytes=4900-5099").statusCode());
        assertEquals(206, get(uri, "bytes=4900-5099").statusCode(), "only once");

        server.requireAuthorization("Basic abc");
        HttpResponse<byte[]> challenged = get(uri, "bytes=0-99");
        assertEquals(401, challenged.statusCode());
        assertTrue(challenged.headers().firstValue("WWW-Authenticate").isPresent());
        HttpResponse<byte[]> answered = client.send(HttpRequest.newBuilder(uri).timeout(TIMEOUT)
                .header("Authorization", "Basic abc").header("Range", "bytes=0-99").build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, answered.statusCode());
        server.requireAuthorization(null);

        server.mode(RangeTestServer.Mode.NO_RANGES);
        HttpResponse<byte[]> whole = get(uri, "bytes=0-99");
        assertEquals(200, whole.statusCode());
        assertArrayEquals(data, whole.body());

        server.mode(RangeTestServer.Mode.GZIP);
        HttpResponse<byte[]> zipped = get(uri, "bytes=0-99");
        assertEquals(206, zipped.statusCode());
        assertEquals("gzip", zipped.headers().firstValue("Content-Encoding").orElse(null));
    }

    @Test
    public void bandwidthSlowsTheAnswer() throws Exception {
        server = RangeTestServer.serving(bytes(20_000)).bandwidth(40_000);
        long start = System.nanoTime();
        assertEquals(20_000, get(server.uri("/doc.pdf"), null).body().length);
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(millis >= 400, "20 KB at 40 KB/s took " + millis + " ms");
    }

    @Test
    public void aDirectoryIsServedAndListedButNotLeftBy(@TempDir Path dir) throws Exception {
        Path sub = Files.createDirectories(dir.resolve("a b"));
        byte[] data = bytes(5000);
        Files.write(sub.resolve("one.pdf"), data);
        Files.write(dir.resolve("two.PDF"), bytes(10));
        Files.write(dir.resolve("notes.txt"), bytes(10));
        Path outside = Files.createTempFile("range-test-server", ".pdf");
        try {
            server = RangeTestServer.servingDirectory(dir, 0);
            HttpResponse<byte[]> range = get(server.uri("/a%20b/one.pdf"), "bytes=-100");
            assertEquals(206, range.statusCode());
            assertArrayEquals(Arrays.copyOfRange(data, 4900, 5000), range.body());

            String listing = new String(get(server.uri("/"), null).body(), StandardCharsets.UTF_8);
            List<String> lines = new ArrayList<>(Arrays.asList(listing.trim().split("\n")));
            assertEquals(List.of(server.uri("/a%20b/one.pdf").toString(), server.uri("/two.PDF").toString()),
                    lines, "every PDF, and nothing else");

            assertEquals(404, get(server.uri("/missing.pdf"), null).statusCode());
            assertEquals(404, get(server.uri("/../" + outside.getFileName()), null).statusCode());
            assertEquals(404, get(server.uri("/%2e%2e/" + outside.getFileName()), null).statusCode(),
                    "an encoded .. doesn't leave the folder either");
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    public void headIsAnsweredWithoutABody() throws Exception {
        server = RangeTestServer.serving(bytes(1000));
        HttpResponse<byte[]> head = client.send(HttpRequest.newBuilder(server.uri("/doc.pdf")).timeout(TIMEOUT)
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, head.statusCode());
        assertEquals(0, head.body().length);
        assertEquals("HEAD", server.requests().get(0).getMethod());
    }

    @Test
    public void parseRangeReadsOneRangeOnly() {
        assertArrayEquals(new long[]{0, 9}, RangeTestServer.parseRange("bytes=0-9", 100));
        assertArrayEquals(new long[]{90, 99}, RangeTestServer.parseRange("bytes=90-", 100));
        assertArrayEquals(new long[]{80, 99}, RangeTestServer.parseRange("bytes=-20", 100));
        assertNull(RangeTestServer.parseRange("bytes=-0", 100));
        assertNull(RangeTestServer.parseRange("bytes=100-", 100));
        assertNull(RangeTestServer.parseRange("bytes=9-3", 100));
        assertNull(RangeTestServer.parseRange("bytes=-", 100));
        assertNull(RangeTestServer.parseRange("items=0-9", 100));
        assertNull(RangeTestServer.parseRange(null, 100));
    }
}
