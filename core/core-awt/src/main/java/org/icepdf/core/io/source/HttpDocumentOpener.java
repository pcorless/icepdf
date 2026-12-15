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

import org.icepdf.core.pobjects.UrlLoadOptions;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.http.HttpClient;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Starts fetching an {@code http} or {@code https} document as {@link UrlLoadOptions} says (GH-662): whole, or
 * as a {@link RangeCache} seeded with the first chunk and the end of the file, which are asked for together
 * (GH-723).
 */
public final class HttpDocumentOpener {

    /**
     * Bytes a range source fetches from the end of the file on opening: Trailer looks up to 32000 back for
     * startxref.
     */
    public static final int TAIL_FETCH = 64 * 1024;

    private static final Logger logger = Logger.getLogger(HttpDocumentOpener.class.getName());

    private HttpDocumentOpener() {
    }

    /** What {@link #open} fetched: the whole document, or a range cache to read it from. */
    public static final class Fetched {
        private final byte[] wholeDocument;
        private final RangeCache rangeCache;

        private Fetched(byte[] wholeDocument, RangeCache rangeCache) {
            this.wholeDocument = wholeDocument;
            this.rangeCache = rangeCache;
        }

        /** @return the document, when it was sent whole; null when it's fetched in ranges */
        public byte[] getWholeDocument() {
            return wholeDocument;
        }

        /** @return the cache the document is fetched through; null when it was sent whole */
        public RangeCache getRangeCache() {
            return rangeCache;
        }
    }

    /**
     * @return true for an {@code http} or {@code https} URL, which {@link #open} fetches
     */
    public static boolean isHttp(URL url) {
        String scheme = url.getProtocol().toLowerCase(Locale.ROOT);
        return scheme.equals("http") || scheme.equals("https");
    }

    /**
     * Fetches the document whole when range requests are off or the server doesn't serve ranges; otherwise
     * fetches its first chunk and, best effort, its end, and returns a cache seeded with them.
     */
    public static Fetched open(URL url, UrlLoadOptions options) throws IOException {
        HttpClient client = options.getHttpClient();
        if (client == null) {
            // redirects are followed by HttpRangeFetcher, which drops the caller's headers on leaving their origin
            HttpClient.Builder builder = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER);
            if (options.getConnectTimeout() != null) {
                builder.connectTimeout(options.getConnectTimeout());
            }
            client = builder.build();
        }
        URI uri;
        try {
            uri = url.toURI();
        } catch (URISyntaxException e) {
            throw new IOException("Not a valid URI: " + url, e);
        }
        ThrottledLink link = options.getThrottle() != null ? new ThrottledLink(options.getThrottle()) : null;
        if (!options.isRangeRequests()) {
            byte[] whole = HttpRangeFetcher.fetchAll(client, uri, options.getHeaders(), options.getRequestTimeout());
            return whole(whole, link);
        }
        long sent = System.nanoTime();
        // the end of the file is read next (startxref, the trailer, the cross-reference, see
        // Document.setRangeCache): ask for it now too, rather than once the first chunk is in
        CompletableFuture<TailFetch> tail = fetchTail(client, uri, options, link);
        HttpRangeFetcher.Opened opened = HttpRangeFetcher.open(client, uri, options.getHeaders(),
                options.getRequestTimeout(), options.getChunkSize());
        if (opened.getWholeDocument() != null) {
            tail.cancel(false);
            return whole(opened.getWholeDocument(), link);
        }
        if (link != null) {
            link.transfer(opened.getFirstChunk().length);
        }
        RangeFetcher fetcher = link != null ? link.wrap(opened.getFetcher()) : opened.getFetcher();
        RangeCache cache = new RangeCache(fetcher, options.getChunkSize(), options.getBlockSize(),
                options.getProbeSize(), options.getMaxConcurrentRequests());
        cache.seed(opened.getFirstChunk(), sent, System.nanoTime(), 206);
        TailFetch fetched = joinTail(tail);
        if (fetched != null && !cache.isComplete() && fetched.tail.getTotal() == cache.length()) {
            cache.seed(fetched.tail.getFrom(), fetched.tail.getBytes(), fetched.startNanos, fetched.endNanos, 206);
        }
        return new Fetched(null, cache);
    }

    private static Fetched whole(byte[] whole, ThrottledLink link) {
        if (link != null) {
            link.transfer(whole.length);
        }
        return new Fetched(whole, null);
    }

    /** A tail fetched by {@link #fetchTail}, and when. */
    private static final class TailFetch {
        final HttpRangeFetcher.Tail tail;
        final long startNanos;
        final long endNanos;

        TailFetch(HttpRangeFetcher.Tail tail, long startNanos, long endNanos) {
            this.tail = tail;
            this.startNanos = startNanos;
            this.endNanos = endNanos;
        }
    }

    /**
     * Sends {@link HttpRangeFetcher#fetchTail} on a thread of its own, to be answered while the first chunk is.
     */
    private static CompletableFuture<TailFetch> fetchTail(HttpClient client, URI uri, UrlLoadOptions options,
                                                          ThrottledLink link) {
        return CompletableFuture.supplyAsync(() -> {
            long start = System.nanoTime();
            // a block more than Document.setRangeCache reads, so the block its range starts in is whole too
            HttpRangeFetcher.Tail tail = HttpRangeFetcher.fetchTail(client, uri, options.getHeaders(),
                    options.getRequestTimeout(), TAIL_FETCH + options.getBlockSize());
            if (tail == null) {
                return null;
            }
            if (link != null) {
                link.transfer(tail.getBytes().length);
            }
            return new TailFetch(tail, start, System.nanoTime());
        }, task -> {
            Thread thread = new Thread(task, "icepdf-url-tail");
            thread.setDaemon(true);
            thread.start();
        });
    }

    /**
     * @return the tail, or null when it failed: it's only a head start, the parser fetches what it needs anyway
     */
    private static TailFetch joinTail(CompletableFuture<TailFetch> tail) {
        try {
            // join() doesn't heed interrupts: like every network wait here, see Uninterruptibly
            return tail.join();
        } catch (CompletionException | CancellationException e) {
            logger.log(Level.FINE, "Tail of the document not fetched ahead", e);
            return null;
        }
    }
}
