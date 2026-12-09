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

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a server answers is no more trusted than the document: an answer longer than the range asked for, a
 * redirect elsewhere, a malformed Content-Range, and the size of the requests the cache sends.
 */
public class RangeRequestLimitsTest {

    private final List<HttpServer> servers = new CopyOnWriteArrayList<>();

    @AfterEach
    void stop() {
        servers.forEach(s -> s.stop(0));
    }

    private interface Handler {
        void handle(com.sun.net.httpserver.HttpExchange exchange) throws IOException;
    }

    private URI serve(String host, Handler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                handler.handle(exchange);
            } finally {
                exchange.close();
            }
        });
        server.start();
        servers.add(server);
        return URI.create("http://" + host + ":" + server.getAddress().getPort() + "/doc.pdf");
    }

    private static HttpClient client() {
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    }

    // ---- answer size ---------------------------------------------------------------------------------------

    @DisplayName("an answer far longer than the range asked for is cut off, not read whole")
    @Test
    public void oversizedRangeAnswer() throws Exception {
        AtomicInteger written = new AtomicInteger();
        URI uri = serve("127.0.0.1", exchange -> {
            // claims the range it was asked for, then streams 64 MB with no Content-Length
            exchange.getResponseHeaders().add("Content-Range", "bytes 0-1023/100000000");
            exchange.sendResponseHeaders(206, 0);
            byte[] block = new byte[64 * 1024];
            try (OutputStream out = exchange.getResponseBody()) {
                for (int i = 0; i < 1024; i++) {
                    out.write(block);
                    written.addAndGet(block.length);
                }
            } catch (IOException e) {
                // the client hung up: what should happen
            }
        });
        assertThrows(IOException.class, () -> HttpRangeFetcher.open(client(), uri, Map.of(), null, 1024));
        assertTrue(written.get() < 64 * 1024 * 1024, "the whole answer was sent: " + written.get());
    }

    @DisplayName("an answer whose Content-Length is more than asked for is refused before its body is read")
    @Test
    public void oversizedDeclaredAnswer() throws Exception {
        URI uri = serve("127.0.0.1", exchange -> {
            exchange.getResponseHeaders().add("Content-Range", "bytes 0-1023/100000000");
            exchange.sendResponseHeaders(206, 50_000_000);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(new byte[1024]);
                // the JDK 26 server drops a short answer it still holds when the handler closes, sending nothing
                // at all; flushing puts the headers and the 1 KB on the wire, as a real server would
                out.flush();
            } catch (IOException e) {
                // the client hung up
            }
        });
        // the server holds the connection open, so a client that kept reading after refusing would wait forever
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThrows(IOException.class,
                () -> HttpRangeFetcher.open(client(), uri, Map.of(), null, 1024)));
    }

    @DisplayName("an answer whose body stops arriving fails after the request timeout, not never")
    @Test
    public void stalledBody() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        URI uri = serve("127.0.0.1", exchange -> {
            exchange.getResponseHeaders().add("Content-Range", "bytes 0-1023/2048");
            exchange.sendResponseHeaders(206, 1024);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(new byte[100]);
                out.flush();
                release.await(30, TimeUnit.SECONDS);
            } catch (IOException | InterruptedException e) {
                // the client hung up, or the test is over
            }
        });
        try {
            // the client's request timeout stops at the headers: without a watch on the body, this never returns
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThrows(RangeFetchException.class,
                    () -> HttpRangeFetcher.open(client(), uri, Map.of(), Duration.ofMillis(500), 1024)));
        } finally {
            release.countDown();
        }
    }

    // ---- Content-Range -------------------------------------------------------------------------------------

    @DisplayName("a Content-Range with absurdly long numbers is treated as no range, not a parse error")
    @Test
    public void absurdContentRange() throws Exception {
        URI uri = serve("127.0.0.1", exchange -> {
            boolean ranged = exchange.getRequestHeaders().getFirst("Range") != null;
            if (ranged) {
                exchange.getResponseHeaders().add("Content-Range", "bytes 0-1023/" + "9".repeat(30));
                exchange.sendResponseHeaders(206, 1024);
                exchange.getResponseBody().write(new byte[1024]);
            } else {
                exchange.sendResponseHeaders(200, 10);
                exchange.getResponseBody().write(new byte[10]);
            }
        });
        HttpRangeFetcher.Opened opened = HttpRangeFetcher.open(client(), uri, Map.of(), null, 1024);
        assertNull(opened.getFetcher());
        assertEquals(10, opened.getWholeDocument().length, "the server's whole document is read instead");
    }

    // ---- redirects -----------------------------------------------------------------------------------------

    /** Serves 2,048 bytes of ranges, recording the X-Api-Key each request came with. */
    private URI rangeServer(String host, List<String> keys) throws IOException {
        byte[] data = new byte[2048];
        return serve(host, exchange -> {
            keys.add(String.valueOf(exchange.getRequestHeaders().getFirst("X-Api-Key")));
            String[] bounds = exchange.getRequestHeaders().getFirst("Range").substring(6).split("-");
            int start = Integer.parseInt(bounds[0]);
            int end = Math.min(data.length - 1, Integer.parseInt(bounds[1]));
            exchange.getResponseHeaders().add("Content-Range", "bytes " + start + "-" + end + "/" + data.length);
            exchange.sendResponseHeaders(206, end - start + 1);
            exchange.getResponseBody().write(data, start, end - start + 1);
        });
    }

    private URI redirectTo(URI target, AtomicInteger hits) throws IOException {
        return serve("127.0.0.1", exchange -> {
            hits.incrementAndGet();
            exchange.getResponseHeaders().add("Location", target.toString());
            exchange.sendResponseHeaders(302, -1);
        });
    }

    @DisplayName("a redirect to another host is followed without the caller's headers")
    @Test
    public void crossOriginRedirectDropsHeaders() throws Exception {
        List<String> keys = new CopyOnWriteArrayList<>();
        AtomicInteger redirects = new AtomicInteger();
        // "localhost" and "127.0.0.1" are the same machine but different origins
        URI start = redirectTo(rangeServer("localhost", keys), redirects);
        HttpRangeFetcher.Opened opened = HttpRangeFetcher.open(client(), start, Map.of("X-Api-Key", "SECRET"),
                null, 512);
        opened.getFetcher().fetch(1024, new byte[512], 0, 512, new FetchAttempt());
        assertEquals(List.of("null", "null"), keys, "the key must not reach the other host");
        assertEquals(1, redirects.get(), "later ranges go straight to where the first was answered");
    }

    @DisplayName("a redirect within the same origin keeps the caller's headers")
    @Test
    public void sameOriginRedirectKeepsHeaders() throws Exception {
        List<String> keys = new CopyOnWriteArrayList<>();
        // same host and port, other path
        HttpServer self = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        servers.add(self);
        self.createContext("/old.pdf", exchange -> {
            exchange.getResponseHeaders().add("Location", "/doc.pdf");
            exchange.sendResponseHeaders(301, -1);
            exchange.close();
        });
        byte[] data = new byte[2048];
        self.createContext("/doc.pdf", exchange -> {
            keys.add(String.valueOf(exchange.getRequestHeaders().getFirst("X-Api-Key")));
            exchange.getResponseHeaders().add("Content-Range", "bytes 0-511/" + data.length);
            exchange.sendResponseHeaders(206, 512);
            exchange.getResponseBody().write(data, 0, 512);
            exchange.close();
        });
        self.start();
        URI start = URI.create("http://127.0.0.1:" + self.getAddress().getPort() + "/old.pdf");
        HttpRangeFetcher.open(client(), start, Map.of("X-Api-Key", "SECRET"), null, 512);
        assertEquals(List.of("SECRET"), keys);
    }

    @DisplayName("a redirect loop fails after a few hops")
    @Test
    public void redirectLoop() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        URI[] self = new URI[1];
        self[0] = serve("127.0.0.1", exchange -> {
            hits.incrementAndGet();
            exchange.getResponseHeaders().add("Location", self[0].toString());
            exchange.sendResponseHeaders(302, -1);
        });
        assertThrows(IOException.class, () -> HttpRangeFetcher.open(client(), self[0], Map.of(), null, 512));
        assertEquals(HttpRangeFetcher.MAX_REDIRECTS + 1, hits.get());
    }

    @DisplayName("origins compare scheme, host and port, with default ports filled in")
    @Test
    public void origins() {
        assertTrue(HttpRangeFetcher.sameOrigin(URI.create("https://a.example/x"), URI.create("https://A.example:443/y")));
        assertFalse(HttpRangeFetcher.sameOrigin(URI.create("https://a.example/x"), URI.create("http://a.example/x")));
        assertFalse(HttpRangeFetcher.sameOrigin(URI.create("https://a.example/x"), URI.create("https://b.example/x")));
        assertFalse(HttpRangeFetcher.sameOrigin(URI.create("http://a.example/x"), URI.create("http://a.example:8080/x")));
    }

    // ---- request size --------------------------------------------------------------------------------------

    @DisplayName("no single request asks for more than the per-request limit")
    @Test
    public void requestsAreCapped() throws Exception {
        byte[] data = new byte[10 * 1024 * 1024 + 123];
        RangeCacheTest.ArrayFetcher fetcher = new RangeCacheTest.ArrayFetcher(data, 4096);
        int[] largest = new int[1];
        RangeFetcher recording = new RangeFetcher() {
            @Override
            public long length() {
                return fetcher.length();
            }

            @Override
            public void fetch(long from, byte[] target, int offset, int count, FetchAttempt attempt)
                    throws IOException {
                synchronized (largest) {
                    largest[0] = Math.max(largest[0], count);
                }
                fetcher.fetch(from, target, offset, count, attempt);
            }

            @Override
            public void close() {
            }
        };
        RangeCache cache = new RangeCache(recording, 65536, 2048, 512, 4);
        try {
            cache.ensure(0, data.length);
            assertTrue(cache.isComplete());
            assertTrue(largest[0] <= RangeCache.MAX_REQUEST_BYTES, "a request asked for " + largest[0]);
        } finally {
            cache.close();
        }
    }
}
