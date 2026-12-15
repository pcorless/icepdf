# core-test-support

Test support for icepdf. Never published, and not in the distribution.

## RangeTestServer

`org.icepdf.test.http.RangeTestServer` is an HTTP server for documents read in byte ranges. It's built on the JDK's `com.sun.net.httpserver` and has no other dependencies.

**In tests:**

```java
try (RangeTestServer server = RangeTestServer.serving(bytes).delay(Duration.ofMillis(300))) {
    document.setUrl(server.uri("/doc.pdf").toURL(), UrlLoadOptions.defaults());
    assertEquals(2, server.peakConcurrent());
    assertTrue(server.ranges().contains("bytes=0-65535"));
}
```

**What it answers:**
- `bytes=a-b`, `bytes=a-` and suffix `bytes=-n`.
- 416 for a range past the end.
- The whole document for a request with several ranges.
- `HEAD`.

**Fault modes:**
- `mode(NO_RANGES)` and `mode(GZIP)`;
- `busy(n)`: 503 with `Retry-After`;
- `failAt(offset, n)`: 500;
- `requireAuthorization(value)`: 401 without it.

**Slowing it down:** `delay` is per request, before the answer. `bandwidth` is per connection.

**Log:** `requests()` gives each request's range, status, bytes, times, and how many requests were being answered at the time. Also `ranges()`, `requestCount()`, `peakConcurrent()` and `bytesServed()`.

**Against a folder of PDFs**, for the viewer's Open URL and its Network tab:

```
./gradlew :core:core-test-support:rangeServer --args="~/dev/pdf-qa --latency 300 --bandwidth 2048"
```

- Options: `--port` (default 8080), `--latency` in ms, `--bandwidth` in KB/s, `--no-ranges`, `--quiet`.
- `http://127.0.0.1:8080/` lists the address of every PDF under the folder.
- Each request is printed as it's answered.
- The server binds to the loopback address only, and won't serve a path outside the folder.
