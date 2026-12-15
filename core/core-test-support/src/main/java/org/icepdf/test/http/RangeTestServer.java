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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

/**
 * An HTTP server for documents read in byte ranges (GH-725): for tests of range loading, and, from {@link #main},
 * for running a viewer against a folder of PDFs over a slow link.
 * <p>
 * It answers {@code GET} and {@code HEAD}. A {@code Range} of {@code bytes=a-b}, {@code bytes=a-} or a suffix
 * {@code bytes=-n} gets a {@code 206} with a {@code Content-Range}; one that starts past the end gets a {@code 416};
 * a request for several ranges gets the whole document, as a server may answer. Every request is logged
 * ({@link #requests()}), with how many were being answered at the time, so a test can say which ranges a reader
 * asked for and how many it had out at once.
 * <p>
 * The way it answers can change between requests: {@link #mode}, {@link #delay}, {@link #bandwidth},
 * {@link #busy}, {@link #failAt}, {@link #requireAuthorization}. Bound to the loopback address only.
 */
public final class RangeTestServer implements AutoCloseable {

    /** How ranges are answered. */
    public enum Mode {
        /** A 206 for each range. */
        RANGES,
        /** Ranges ignored: every answer is a 200 with the whole document. */
        NO_RANGES,
        /** The whole document gzipped, said to be the range asked for: a range can't be read from it. */
        GZIP
    }

    /** One request, as answered. */
    public static final class Request {
        private final String method;
        private final String path;
        private final String range;
        private final int concurrent;
        private final long startNanos;
        private volatile int status;
        private volatile long bytes;
        private volatile long endNanos = -1;

        Request(String method, String path, String range, int concurrent) {
            this.method = method;
            this.path = path;
            this.range = range;
            this.concurrent = concurrent;
            this.startNanos = System.nanoTime();
        }

        public String getMethod() {
            return method;
        }

        public String getPath() {
            return path;
        }

        /** @return the Range header, or null */
        public String getRange() {
            return range;
        }

        /** @return true for a suffix range, {@code bytes=-n}: the end of the file */
        public boolean isSuffix() {
            return range != null && range.startsWith("bytes=-");
        }

        /** @return the requests being answered when this one came in, itself included */
        public int getConcurrent() {
            return concurrent;
        }

        /** @return the status answered, or 0 while it's being answered */
        public int getStatus() {
            return status;
        }

        /** @return the body bytes written */
        public long getBytes() {
            return bytes;
        }

        /** @return when it came in, {@link System#nanoTime()} */
        public long getStartNanos() {
            return startNanos;
        }

        /** @return when its answer was written, or -1 while it's being answered */
        public long getEndNanos() {
            return endNanos;
        }

        /**
         * @param length the document's length
         * @return the first and last byte asked for, clipped to the document, or null for no single range
         */
        public long[] bounds(long length) {
            return parseRange(range, length);
        }

        @Override
        public String toString() {
            return method + " " + path + (range != null ? " " + range : "") + " -> " + status + " " + bytes + " B";
        }
    }

    private static final Pattern RANGE = Pattern.compile("bytes=(\\d*)-(\\d*)");

    private final HttpServer server;
    private final ExecutorService executor;
    private final Path root;
    private volatile byte[] document;
    private volatile Mode mode = Mode.RANGES;
    private volatile long delayMillis;
    private volatile long bytesPerSecond;
    private volatile String authorization;
    private volatile long failAt = -1;
    private volatile PrintStream echo;
    private final AtomicInteger busyLeft = new AtomicInteger();
    private final AtomicInteger failuresLeft = new AtomicInteger();
    private final AtomicInteger live = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();
    private final AtomicLong bytesServed = new AtomicLong();
    private final List<Request> requests = new CopyOnWriteArrayList<>();

    private RangeTestServer(Path root, byte[] document, int port, int threads) throws IOException {
        this.root = root != null ? root.toAbsolutePath().normalize() : null;
        this.document = document;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", this::serve);
        executor = Executors.newFixedThreadPool(threads, task -> {
            Thread thread = new Thread(task, "range-test-server");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(executor);
        server.start();
    }

    /**
     * @return a server that answers every path with {@code document}, on a free port
     */
    public static RangeTestServer serving(byte[] document) throws IOException {
        return new RangeTestServer(null, document, 0, 8);
    }

    /**
     * @return a server that answers a path with the file at that path under {@code root}, on {@code port}, or a
     * free port for 0
     */
    public static RangeTestServer servingDirectory(Path root, int port) throws IOException {
        if (!Files.isDirectory(root)) {
            throw new IOException("Not a directory: " + root);
        }
        return new RangeTestServer(root, null, port, 16);
    }

    /** Answers every path with {@code bytes} from now on (a server made by {@link #serving}). */
    public RangeTestServer document(byte[] bytes) {
        document = bytes;
        return this;
    }

    public RangeTestServer mode(Mode mode) {
        this.mode = mode;
        return this;
    }

    /** Waits this long before each answer, so that requests sent together are out together. */
    public RangeTestServer delay(Duration delay) {
        delayMillis = delay.toMillis();
        return this;
    }

    /** Writes each answer at this rate, per connection; 0 for no limit. */
    public RangeTestServer bandwidth(long bytesPerSecond) {
        this.bytesPerSecond = bytesPerSecond;
        return this;
    }

    /**
     * Answers the next {@code count} range requests with a 503 and {@code Retry-After: 0}. The first chunk
     * ({@code bytes=0-}) and the tail ({@code bytes=-n}) asked for on opening are let through: only a range read
     * later is retried.
     */
    public RangeTestServer busy(int count) {
        busyLeft.set(count);
        return this;
    }

    /** @return the busy answers still to give */
    public int busyLeft() {
        return busyLeft.get();
    }

    /** Answers the next {@code count} range requests that cover {@code offset} with a 500. */
    public RangeTestServer failAt(long offset, int count) {
        failAt = offset;
        failuresLeft.set(count);
        return this;
    }

    /** Answers 401 to a request without this {@code Authorization} header; null for none. */
    public RangeTestServer requireAuthorization(String value) {
        authorization = value;
        return this;
    }

    /** Prints each request as it's answered. */
    public RangeTestServer echo(PrintStream out) {
        echo = out;
        return this;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    /** @return the address of {@code path} (which starts with a slash) on this server */
    public URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port() + path);
    }

    /** @return the requests answered so far, oldest first */
    public List<Request> requests() {
        return new ArrayList<>(requests);
    }

    /** @return the Range headers asked for so far, oldest first */
    public List<String> ranges() {
        return requests.stream().map(Request::getRange).filter(r -> r != null).collect(Collectors.toList());
    }

    public int requestCount() {
        return requests.size();
    }

    public int rangeRequestCount() {
        return (int) requests.stream().filter(r -> r.getRange() != null).count();
    }

    /** @return the most requests answered at once */
    public int peakConcurrent() {
        return peak.get();
    }

    /** @return body bytes written, in every answer */
    public long bytesServed() {
        return bytesServed.get();
    }

    /** Forgets the requests and counts so far; the way of answering stays. */
    public void resetLog() {
        requests.clear();
        peak.set(0);
        bytesServed.set(0);
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void serve(HttpExchange exchange) throws IOException {
        String range = exchange.getRequestHeaders().getFirst("Range");
        int concurrent = live.incrementAndGet();
        peak.accumulateAndGet(concurrent, Math::max);
        Request request = new Request(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(), range,
                concurrent);
        requests.add(request);
        try {
            pause(delayMillis);
            answer(exchange, request);
        } catch (IOException | RuntimeException e) {
            if (request.status == 0) {
                request.status = -1;
            }
            throw e;
        } finally {
            request.endNanos = System.nanoTime();
            live.decrementAndGet();
            exchange.close();
            PrintStream out = echo;
            if (out != null) {
                out.printf(Locale.ROOT, "%5d ms  %s%n", (request.endNanos - request.startNanos) / 1_000_000,
                        request);
            }
        }
    }

    private void answer(HttpExchange exchange, Request request) throws IOException {
        String method = exchange.getRequestMethod();
        if (!method.equals("GET") && !method.equals("HEAD")) {
            send(exchange, request, 405, null);
            return;
        }
        String required = authorization;
        if (required != null && !required.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"range-test-server\"");
            send(exchange, request, 401, null);
            return;
        }
        Content data = root != null ? file(exchange, request) : Content.of(document);
        if (data == null) {
            return; // answered: a listing or a 404
        }
        String range = request.getRange();
        if (range != null && mode != Mode.NO_RANGES) {
            if (!range.startsWith("bytes=0-") && !request.isSuffix()
                    && busyLeft.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                exchange.getResponseHeaders().add("Retry-After", "0");
                send(exchange, request, 503, null);
                return;
            }
            long[] bounds = parseRange(range, data.length());
            if (bounds != null && failAt >= 0 && bounds[0] <= failAt && failAt <= bounds[1]
                    && failuresLeft.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                send(exchange, request, 500, null);
                return;
            }
        }
        exchange.getResponseHeaders().add("Accept-Ranges", mode == Mode.NO_RANGES ? "none" : "bytes");
        if (mode == Mode.GZIP) {
            ByteArrayOutputStream zipped = new ByteArrayOutputStream();
            try (GZIPOutputStream gzip = new GZIPOutputStream(zipped)) {
                gzip.write(data.read(0, (int) data.length()));
            }
            byte[] body = zipped.toByteArray();
            exchange.getResponseHeaders().add("Content-Encoding", "gzip");
            if (range != null) {
                exchange.getResponseHeaders().add("Content-Range", "bytes 0-" + (body.length - 1) + "/" + body.length);
            }
            send(exchange, request, range != null ? 206 : 200, body);
            return;
        }
        if (range == null || mode == Mode.NO_RANGES
                || range.contains(",") || !RANGE.matcher(range.trim()).matches()) {
            // no range, or several, or none we read: the whole document
            send(exchange, request, 200, data.read(0, (int) data.length()));
            return;
        }
        long[] bounds = parseRange(range, data.length());
        if (bounds == null) {
            exchange.getResponseHeaders().add("Content-Range", "bytes */" + data.length());
            send(exchange, request, 416, null);
            return;
        }
        exchange.getResponseHeaders().add("Content-Range", "bytes " + bounds[0] + "-" + bounds[1] + "/"
                + data.length());
        send(exchange, request, 206, data.read(bounds[0], (int) (bounds[1] - bounds[0] + 1)));
    }

    /** What a path serves: a document in memory, or a file read a range at a time. */
    private interface Content {
        long length() throws IOException;

        byte[] read(long from, int count) throws IOException;

        static Content of(byte[] bytes) {
            return new Content() {
                @Override
                public long length() {
                    return bytes.length;
                }

                @Override
                public byte[] read(long from, int count) {
                    byte[] out = new byte[count];
                    System.arraycopy(bytes, (int) from, out, 0, count);
                    return out;
                }
            };
        }

        static Content of(Path file) {
            return new Content() {
                @Override
                public long length() throws IOException {
                    return Files.size(file);
                }

                @Override
                public byte[] read(long from, int count) throws IOException {
                    byte[] out = new byte[count];
                    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
                        ByteBuffer buffer = ByteBuffer.wrap(out);
                        while (buffer.hasRemaining()) {
                            if (channel.read(buffer, from + buffer.position()) < 0) {
                                throw new IOException("Short read of " + file);
                            }
                        }
                    }
                    return out;
                }
            };
        }
    }

    /** @return the file a path names under the root, or null once a listing or a 404 is answered */
    private Content file(HttpExchange exchange, Request request) throws IOException {
        String path = URLDecoder.decode(exchange.getRequestURI().getRawPath(), StandardCharsets.UTF_8);
        Path file = root.resolve(path.replaceFirst("^/+", "")).normalize();
        if (!file.startsWith(root)) {
            send(exchange, request, 404, null);
            return null;
        }
        if (Files.isDirectory(file)) {
            exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
            send(exchange, request, 200, listing(file).getBytes(StandardCharsets.UTF_8));
            return null;
        }
        if (!Files.isRegularFile(file)) {
            send(exchange, request, 404, null);
            return null;
        }
        exchange.getResponseHeaders().add("Content-Type", "application/pdf");
        return Content.of(file);
    }

    /** One address a line, of the PDFs under {@code dir}: to copy into a viewer's Open URL. */
    private String listing(Path dir) throws IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(p -> Files.isRegularFile(p)
                            && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".pdf"))
                    .sorted()
                    .map(p -> uri(encode(root.relativize(p))).toString())
                    .collect(Collectors.joining("\n", "", "\n"));
        }
    }

    private static String encode(Path relative) {
        StringBuilder path = new StringBuilder();
        for (Path part : relative) {
            path.append('/');
            for (byte b : part.toString().getBytes(StandardCharsets.UTF_8)) {
                char c = (char) (b & 0xff);
                if (c < 0x80 && (Character.isLetterOrDigit(c) || "-._~".indexOf(c) >= 0)) {
                    path.append(c);
                } else {
                    path.append(String.format(Locale.ROOT, "%%%02X", b & 0xff));
                }
            }
        }
        return path.toString();
    }

    private void send(HttpExchange exchange, Request request, int status, byte[] body) throws IOException {
        boolean head = exchange.getRequestMethod().equals("HEAD");
        request.status = status;
        if (body == null || head) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            long rate = bytesPerSecond;
            int slice = rate > 0 ? (int) Math.max(1024, Math.min(64 * 1024, rate / 10)) : body.length;
            for (int at = 0; at < body.length; at += slice) {
                int count = Math.min(slice, body.length - at);
                out.write(body, at, count);
                request.bytes += count;
                bytesServed.addAndGet(count);
                if (rate > 0) {
                    pause(count * 1000L / rate);
                }
            }
        }
    }

    /**
     * @return the first and last byte of a single range, clipped to the document; null for a range past the
     * end, an empty suffix, or no range read
     */
    public static long[] parseRange(String range, long length) {
        if (range == null) {
            return null;
        }
        Matcher m = RANGE.matcher(range.trim());
        if (!m.matches() || (m.group(1).isEmpty() && m.group(2).isEmpty())) {
            return null;
        }
        if (m.group(1).isEmpty()) {
            long suffix = Long.parseLong(m.group(2));
            if (suffix == 0 || length == 0) {
                return null;
            }
            return new long[]{Math.max(0, length - suffix), length - 1};
        }
        long start = Long.parseLong(m.group(1));
        long end = m.group(2).isEmpty() ? length - 1 : Math.min(length - 1, Long.parseLong(m.group(2)));
        if (start >= length || end < start) {
            return null;
        }
        return new long[]{start, end};
    }

    private static void pause(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Serves a folder of PDFs, for a viewer's Open URL: {@code RangeTestServer <folder> [--port n]
     * [--latency ms] [--bandwidth KB/s] [--no-ranges] [--quiet]}. The folder's root lists the address of every
     * PDF under it. Each request waits the latency before it's answered, so requests sent together overlap as
     * on a real link; the bandwidth is per connection.
     */
    public static void main(String[] args) throws Exception {
        Path folder = null;
        int port = 8080;
        long latency = 0;
        long kilobytesPerSecond = 0;
        boolean ranges = true;
        boolean quiet = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port":
                    port = Integer.parseInt(args[++i]);
                    break;
                case "--latency":
                    latency = Long.parseLong(args[++i].replace("ms", ""));
                    break;
                case "--bandwidth":
                    kilobytesPerSecond = Long.parseLong(args[++i]);
                    break;
                case "--no-ranges":
                    ranges = false;
                    break;
                case "--quiet":
                    quiet = true;
                    break;
                default:
                    if (args[i].startsWith("--")) {
                        throw new IllegalArgumentException("Unknown option " + args[i]);
                    }
                    folder = Paths.get(args[i].replaceFirst("^~", System.getProperty("user.home")));
            }
        }
        if (folder == null) {
            System.err.println("usage: RangeTestServer <folder> [--port 8080] [--latency ms] [--bandwidth KB/s]"
                    + " [--no-ranges] [--quiet]");
            System.exit(2);
        }
        RangeTestServer server = servingDirectory(folder, port)
                .delay(Duration.ofMillis(latency))
                .bandwidth(kilobytesPerSecond * 1024)
                .mode(ranges ? Mode.RANGES : Mode.NO_RANGES);
        if (!quiet) {
            server.echo(System.out);
        }
        System.out.println("Serving " + folder.toAbsolutePath().normalize() + " at " + server.uri("/")
                + " (latency " + latency + " ms, bandwidth "
                + (kilobytesPerSecond > 0 ? kilobytesPerSecond + " KB/s" : "unlimited")
                + (ranges ? "" : ", no ranges") + "); the root lists every PDF");
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }
}
