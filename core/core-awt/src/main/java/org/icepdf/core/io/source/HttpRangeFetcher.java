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

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fetches byte ranges of a document over HTTP range requests (GH-662).
 * <p>
 * {@link #open} asks for the first chunk with a {@code Range} header. A {@code 206 Partial Content} answer with a
 * {@code Content-Range} total, and no transfer compression, makes a range fetcher; anything else means the server
 * can't serve ranges, and the answer is read to the end as the whole document instead, so no request is wasted.
 * {@link #fetchTail} asks for the end of the file at the same time.
 */
public final class HttpRangeFetcher implements RangeFetcher {

    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes\\s+(\\d{1,18})-(\\d{1,18})/(\\d{1,18})");

    /** Tries after a 429 or 503 answer before the range fails. */
    static final int BUSY_RETRIES = 2;
    static final long MAX_RETRY_PAUSE_MILLIS = 10_000;

    /** Redirects followed for one request before it fails. */
    static final int MAX_REDIRECTS = 5;

    private final HttpClient client;
    private final URI uri;
    private final Map<String, String> headers;
    private final Duration requestTimeout;
    private final long length;

    /** What {@link #open} learned: a range fetcher and the first chunk, or the whole document. */
    public static final class Opened {
        private final HttpRangeFetcher fetcher;
        private final byte[] firstChunk;
        private final byte[] wholeDocument;

        private Opened(HttpRangeFetcher fetcher, byte[] firstChunk, byte[] wholeDocument) {
            this.fetcher = fetcher;
            this.firstChunk = firstChunk;
            this.wholeDocument = wholeDocument;
        }

        /** @return the fetcher, or null when the server sent the whole document */
        public HttpRangeFetcher getFetcher() {
            return fetcher;
        }

        /** @return the bytes from offset 0 already fetched with the fetcher */
        public byte[] getFirstChunk() {
            return firstChunk;
        }

        /** @return the whole document when the server didn't serve a range, else null */
        public byte[] getWholeDocument() {
            return wholeDocument;
        }
    }

    private HttpRangeFetcher(HttpClient client, URI uri, Map<String, String> headers, Duration requestTimeout,
                             long length) {
        this.client = client;
        this.uri = uri;
        this.headers = headers;
        this.requestTimeout = requestTimeout;
        this.length = length;
    }

    /**
     * Asks for the first {@code firstChunk} bytes of the document.
     *
     * @param client         the client to send requests with
     * @param headers        extra request headers, such as authorization
     * @param requestTimeout the time allowed each request, or null for none
     */
    public static Opened open(HttpClient client, URI uri, Map<String, String> headers, Duration requestTimeout,
                              int firstChunk) throws IOException {
        Endpoint endpoint = new Endpoint(uri, headers);
        HttpResponse<byte[]> response = send(client, endpoint, requestTimeout, "bytes=0-" + (firstChunk - 1),
                BoundedBody.forRange(firstChunk));
        int status = response.statusCode();
        HttpHeaders responseHeaders = response.headers();
        boolean encoded = responseHeaders.firstValue("Content-Encoding")
                .map(v -> !v.equalsIgnoreCase("identity")).orElse(false);
        if (status == 206 && !encoded) {
            Optional<String> contentRange = responseHeaders.firstValue("Content-Range");
            Matcher m = contentRange.map(CONTENT_RANGE::matcher).orElse(null);
            if (m != null && m.matches() && Long.parseLong(m.group(1)) == 0) {
                long total = Long.parseLong(m.group(3));
                byte[] bytes = response.body();
                long expected = Long.parseLong(m.group(2)) + 1;
                if (bytes.length == expected) {
                    // later ranges go straight to where this one was answered, with the headers still owed
                    // there, rather than through the redirect again
                    return new Opened(new HttpRangeFetcher(client, endpoint.uri, endpoint.headers,
                            requestTimeout, total), bytes, null);
                }
            }
            // a partial answer we can't place: ask again for everything
            return new Opened(null, null, fetchAll(client, endpoint.uri, endpoint.headers, requestTimeout));
        }
        if (status >= 200 && status < 300) {
            // the server ignored the range and sent the document
            return new Opened(null, null, response.body());
        }
        throw new IOException("HTTP " + status + " for " + uri);
    }

    /** The document's last bytes, as {@link #fetchTail} found them. */
    public static final class Tail {
        private final long from;
        private final long total;
        private final byte[] bytes;

        private Tail(long from, long total, byte[] bytes) {
            this.from = from;
            this.total = total;
            this.bytes = bytes;
        }

        /** @return the offset of the first byte */
        public long getFrom() {
            return from;
        }

        /** @return the document's length, as the answer gave it */
        public long getTotal() {
            return total;
        }

        public byte[] getBytes() {
            return bytes;
        }
    }

    /**
     * Asks for the last {@code size} bytes of the document with a suffix range ({@code bytes=-size}), to send
     * alongside {@link #open}: the parser reads the end of the file next, for {@code startxref}, the trailer and
     * usually the cross-reference, so asking for it at once saves a round trip (GH-723).
     * <p>
     * Best effort: anything but a well-formed {@code 206} for the end of the file gives null, and the bytes are
     * fetched later as they would have been. A server that ignores ranges would answer with the whole document,
     * so a {@code 2xx} that isn't a {@code 206} is refused before its body is read: the document isn't sent twice.
     *
     * @return the tail, or null when there's none to use
     */
    public static Tail fetchTail(HttpClient client, URI uri, Map<String, String> headers, Duration requestTimeout,
                                 int size) {
        try {
            HttpResponse<byte[]> response = send(client, new Endpoint(uri, headers), requestTimeout,
                    "bytes=-" + size, new BoundedBody(status -> status == 206 ? size
                            : status >= 200 && status < 300 ? 0 : BoundedBody.MAX_OTHER));
            boolean encoded = response.headers().firstValue("Content-Encoding")
                    .map(v -> !v.equalsIgnoreCase("identity")).orElse(false);
            if (response.statusCode() != 206 || encoded) {
                return null;
            }
            Matcher m = response.headers().firstValue("Content-Range").map(CONTENT_RANGE::matcher).orElse(null);
            if (m == null || !m.matches()) {
                return null;
            }
            long from = Long.parseLong(m.group(1));
            long last = Long.parseLong(m.group(2));
            long total = Long.parseLong(m.group(3));
            byte[] bytes = response.body();
            if (last != total - 1 || from > last || bytes.length != last - from + 1) {
                return null;
            }
            return new Tail(from, total, bytes);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Fetches the whole document with one plain request.
     */
    public static byte[] fetchAll(HttpClient client, URI uri, Map<String, String> headers, Duration timeout)
            throws IOException {
        HttpResponse<byte[]> response = send(client, new Endpoint(uri, headers), timeout, null,
                BoundedBody.forDocument());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("HTTP " + response.statusCode() + " for " + uri);
        }
        return response.body();
    }

    private static HttpRequest.Builder request(URI uri, Map<String, String> headers, Duration timeout) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri).GET();
        if (timeout != null) {
            builder.timeout(timeout);
        }
        // a compressed transfer can't be addressed by byte range
        builder.header("Accept-Encoding", "identity");
        headers.forEach(builder::header);
        return builder;
    }

    /**
     * Where requests go and the caller's headers that go with them. Following a redirect to another origin
     * drops the headers: they were meant for the server the caller named.
     */
    static final class Endpoint {
        URI uri;
        Map<String, String> headers;

        Endpoint(URI uri, Map<String, String> headers) {
            this.uri = uri;
            this.headers = headers;
        }
    }

    /**
     * Sends a request, following redirects here rather than in the client, and waits for the answer.
     * <p>
     * The client is built not to follow redirects (see {@code Document.setUrl}) because it would send the
     * caller's headers on to wherever a redirect points: the JDK client drops Authorization and Cookie on a
     * redirect to another host, but not an API key in a header of the caller's own. Here a redirect to
     * another origin drops all of them, one from https to http is refused, and at most {@link #MAX_REDIRECTS}
     * are followed. The endpoint is left at the last one, for later requests to go to directly.
     */
    static HttpResponse<byte[]> send(HttpClient client, Endpoint endpoint, Duration timeout, String range,
                                     HttpResponse.BodyHandler<byte[]> body) throws IOException {
        for (int redirects = 0; ; redirects++) {
            HttpRequest.Builder builder = request(endpoint.uri, endpoint.headers, timeout);
            if (range != null) {
                builder.header("Range", range);
            }
            HttpResponse<byte[]> response = send(client, builder.build(), body);
            String location = isRedirect(response.statusCode())
                    ? response.headers().firstValue("Location").orElse(null) : null;
            if (location == null) {
                return response;
            }
            if (redirects >= MAX_REDIRECTS) {
                throw new RangeFetchException("Too many redirects from " + endpoint.uri, null);
            }
            URI next;
            try {
                next = endpoint.uri.resolve(location.trim());
            } catch (IllegalArgumentException e) {
                throw new RangeFetchException("Bad redirect from " + endpoint.uri + ": " + location, e);
            }
            String scheme = next.getScheme() == null ? "" : next.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                throw new RangeFetchException("Redirect from " + endpoint.uri + " to " + next + " not followed", null);
            }
            if (scheme.equals("http") && "https".equalsIgnoreCase(endpoint.uri.getScheme())) {
                throw new RangeFetchException("Redirect from " + endpoint.uri + " to insecure " + next
                        + " not followed", null);
            }
            if (!sameOrigin(endpoint.uri, next)) {
                endpoint.headers = Map.of();
            }
            endpoint.uri = next;
        }
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    static boolean sameOrigin(URI a, URI b) {
        return String.valueOf(a.getScheme()).equalsIgnoreCase(String.valueOf(b.getScheme()))
                && String.valueOf(a.getHost()).equalsIgnoreCase(String.valueOf(b.getHost()))
                && port(a) == port(b);
    }

    private static int port(URI uri) {
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /**
     * Sends a request and waits for the answer without heeding interrupts: a renderer that cancels its page
     * interrupts its thread, and the bytes it was waiting for are worth keeping (they're read like a slow disk
     * read). The thread stays interrupted for its caller to see. The body handler bounds how much of the answer
     * is read.
     * <p>
     * On JDK 11 the client's request timeout stops counting once the headers are in, so it can't see a body
     * that stalls: a server that sends its headers and then nothing would hold this thread, and a fetch permit,
     * for good. Here the body has to keep arriving: the request fails once a whole request timeout passes with
     * no bytes. JDK 26's client times the body as well, so there a transfer must also finish within the
     * request timeout.
     */
    private static HttpResponse<byte[]> send(HttpClient client, HttpRequest request,
                                             HttpResponse.BodyHandler<byte[]> body) throws IOException {
        AtomicLong received = new AtomicLong();
        HttpResponse.BodyHandler<byte[]> counted = info -> new CountingSubscriber<>(body.apply(info), received);
        // byte arrays keep clear of JDK 11's response InputStream, whose internal assertion fails under -ea
        CompletableFuture<HttpResponse<byte[]>> response = client.sendAsync(request, counted);
        Duration idle = request.timeout().orElse(null);
        boolean interrupted = false;
        try {
            if (idle == null) {
                return response.join();
            }
            long seen = -1;
            while (true) {
                try {
                    return response.get(idle.toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (TimeoutException e) {
                    long now = received.get();
                    if (now == seen) {
                        // stops the exchange where the client supports it (JDK 16 and later)
                        response.cancel(true);
                        throw new RangeFetchException("No data from " + request.uri() + " for " + idle
                                + " after " + now + " bytes", e);
                    }
                    seen = now;
                }
            }
        } catch (ExecutionException | CompletionException | CancellationException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new RangeFetchException("Could not fetch " + request.uri() + ": " + cause, cause);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Counts the bytes of a body as they arrive, for {@link #send} to tell a slow transfer from a stalled one. */
    private static final class CountingSubscriber<T> implements HttpResponse.BodySubscriber<T> {
        private final HttpResponse.BodySubscriber<T> delegate;
        private final AtomicLong received;

        CountingSubscriber(HttpResponse.BodySubscriber<T> delegate, AtomicLong received) {
            this.delegate = delegate;
            this.received = received;
        }

        @Override
        public CompletionStage<T> getBody() {
            return delegate.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            delegate.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            for (ByteBuffer item : items) {
                received.addAndGet(item.remaining());
            }
            delegate.onNext(items);
        }

        @Override
        public void onError(Throwable throwable) {
            delegate.onError(throwable);
        }

        @Override
        public void onComplete() {
            delegate.onComplete();
        }
    }

    private static boolean isBusy(int status) {
        return status == 429 || status == 503;
    }

    /**
     * @return the pause a busy answer asks for in Retry-After's seconds, else one that doubles each retry;
     * at most {@link #MAX_RETRY_PAUSE_MILLIS}
     */
    static long retryAfterMillis(HttpResponse<?> response, int retry) {
        long millis = 500L << retry;
        String retryAfter = response.headers().firstValue("Retry-After").orElse(null);
        if (retryAfter != null) {
            try {
                millis = Long.parseLong(retryAfter.trim()) * 1000;
            } catch (NumberFormatException e) {
                // an HTTP date: keep the doubling pause
            }
        }
        return Math.max(0, Math.min(millis, MAX_RETRY_PAUSE_MILLIS));
    }

    @Override
    public long length() {
        return length;
    }

    @Override
    public void fetch(long from, byte[] target, int offset, int count, FetchAttempt attempt) throws IOException {
        long last = from + count - 1;
        String range = "bytes=" + from + "-" + last;
        Endpoint endpoint = new Endpoint(uri, headers);
        HttpResponse<byte[]> response = send(client, endpoint, requestTimeout, range, BoundedBody.forRange(count));
        attempt.status = response.statusCode();
        // a server that says it's busy gets a pause, as long as it asks for (within reason), then another try
        for (int retry = 1; retry <= BUSY_RETRIES && isBusy(response.statusCode()); retry++) {
            long pause = retryAfterMillis(response, retry);
            Uninterruptibly.sleep(pause);
            attempt.retries = retry;
            attempt.retryWaitMillis += pause;
            response = send(client, endpoint, requestTimeout, range, BoundedBody.forRange(count));
            attempt.status = response.statusCode();
        }
        if (response.statusCode() != 206) {
            throw new RangeFetchException("HTTP " + response.statusCode() + " for range " + from + "-" + last
                    + " of " + uri);
        }
        Matcher m = response.headers().firstValue("Content-Range").map(CONTENT_RANGE::matcher).orElse(null);
        if (m == null || !m.matches() || Long.parseLong(m.group(1)) != from) {
            throw new RangeFetchException("Range " + from + "-" + last + " of " + uri + " answered with "
                    + response.headers().firstValue("Content-Range").orElse("no Content-Range"));
        }
        byte[] body = response.body();
        if (body.length != count) {
            throw new RangeFetchException("Short range " + from + "-" + last + " of " + uri + ": " + body.length + " bytes");
        }
        System.arraycopy(body, 0, target, offset, count);
    }
}
