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
package org.icepdf.fx.ri.app;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SingleInstanceTest {

    @TempDir
    Path dir;

    private final List<SingleInstance> primaries = new ArrayList<>();
    private long savedTimeout;
    private long savedRetry;

    @BeforeEach
    void shortTimeouts() {
        savedTimeout = SingleInstance.handOffTimeoutMillis;
        savedRetry = SingleInstance.connectRetryMillis;
        SingleInstance.handOffTimeoutMillis = 1_000;
        SingleInstance.connectRetryMillis = 300;
    }

    @AfterEach
    void closePrimaries() {
        primaries.forEach(SingleInstance::close);
        SingleInstance.handOffTimeoutMillis = savedTimeout;
        SingleInstance.connectRetryMillis = savedRetry;
    }

    private SingleInstance primary() {
        SingleInstance.Result result = SingleInstance.start(dir, List.of());
        SingleInstance instance = assertInstanceOf(SingleInstance.Primary.class, result).instance();
        primaries.add(instance);
        return instance;
    }

    @DisplayName("the first launch listens; a second hands its arguments to it and is done")
    @Test
    void handsOff() {
        List<List<String>> received = Collections.synchronizedList(new ArrayList<>());
        primary().listen(args -> received.add(args));

        List<String> args = List.of("/tmp/a b.pdf", "/tmp/\u00e9t\u00e9.pdf", "https://example.com/x.pdf");
        assertInstanceOf(SingleInstance.HandedOff.class, SingleInstance.start(dir, args));
        assertEquals(List.of(args), received);

        // with no file: the running viewer comes to the front
        assertInstanceOf(SingleInstance.HandedOff.class, SingleInstance.start(dir, List.of()));
        assertEquals(List.of(), received.get(1));
    }

    @DisplayName("arguments the running viewer doesn't take (it's closing) start a viewer of its own")
    @Test
    void notTaken() {
        primary().listen(args -> false);
        assertInstanceOf(SingleInstance.Alone.class, SingleInstance.start(dir, List.of("/tmp/x.pdf")));
    }

    @DisplayName("a running viewer that never answers doesn't keep a launch waiting past the timeout")
    @Test
    void neverAnswers() {
        primary(); // holds the lock and the socket, but never listens
        long start = System.nanoTime();
        assertInstanceOf(SingleInstance.Alone.class, SingleInstance.start(dir, List.of("/tmp/x.pdf")));
        // two attempts: the handoff times out, then the lock is still held
        assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000);
    }

    @DisplayName("once the running viewer closes, the next launch takes over, even over a crashed viewer's socket file")
    @Test
    void takesOver() throws Exception {
        // closed properly: the socket file is gone and the lock free
        primary().close();
        assertFalse(Files.exists(dir.resolve("instance.sock")));
        primary().close();

        // a crash leaves the socket file behind, but not the lock
        Files.writeString(dir.resolve("instance.sock"), "stale");
        primary().listen(args -> true);
        assertInstanceOf(SingleInstance.HandedOff.class, SingleInstance.start(dir, List.of()));
    }

    @DisplayName("turned off by the system property, every launch is alone")
    @Test
    void turnedOff() {
        primary().listen(args -> true);
        assertInstanceOf(SingleInstance.Alone.class, SingleInstance.start(dir, List.of(), "false"));
        assertInstanceOf(SingleInstance.HandedOff.class, SingleInstance.start(dir, List.of(), null));
    }

    @DisplayName("a connection that doesn't speak the protocol is turned away, and the next launch still hands off")
    @Test
    void wrongProtocol() throws Exception {
        List<List<String>> received = Collections.synchronizedList(new ArrayList<>());
        primary().listen(args -> received.add(args));
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(dir.resolve("instance.sock")));
            DataOutputStream out = new DataOutputStream(Channels.newOutputStream(channel));
            out.writeInt(0x47455420); // "GET "
            out.writeInt(1);
            out.flush();
            assertEquals(0, Channels.newInputStream(channel).read());
        }
        assertInstanceOf(SingleInstance.HandedOff.class, SingleInstance.start(dir, List.of("/tmp/x.pdf")));
        assertEquals(List.of(List.of("/tmp/x.pdf")), received);
    }
}
