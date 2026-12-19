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

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * One viewer per user: a second launch (a PDF opened from the file manager while the viewer runs)
 * hands its files to the running viewer and exits, rather than starting another JVM.
 * <p>
 * The running viewer holds a lock on {@code instance.lock} in the viewer's folder for as long as it
 * runs, and listens on the Unix-domain socket {@code instance.sock} beside it; the file system's
 * permissions decide who can connect, so there is no network port.  A launch that can't take the
 * lock connects, sends its arguments and waits until the running viewer has taken them; if it can't
 * connect, or the viewer doesn't take them in time (it is hung, or closing), the launch starts a
 * viewer of its own, so a file is never lost.  The lock goes with the process, however it ends; a
 * socket file left behind by a crash is replaced by the next viewer to take the lock.
 * <p>
 * Off with {@code -D}{@value #PROPERTY}{@code =false}.
 */
final class SingleInstance implements AutoCloseable {

    private static final Logger logger = Logger.getLogger(SingleInstance.class.getName());

    /** System property: {@code false} starts every launch as a viewer of its own. */
    static final String PROPERTY = "org.icepdf.fx.viewer.singleInstance";

    private static final int MAGIC = 0x69636570; // "icep"
    private static final int VERSION = 1;
    // more than any file manager passes; a bound on what a connection can make the viewer read
    private static final int MAX_ARGUMENTS = 1000;

    /** How long a launch waits for the running viewer to take its files. */
    static long handOffTimeoutMillis = 10_000;
    /** How long a launch retries connecting, while the running viewer may still be binding its socket. */
    static long connectRetryMillis = 3_000;

    /** What {@link #start} found. */
    sealed interface Result {
    }

    /** The files went to the running viewer: this launch is done. */
    record HandedOff() implements Result {
    }

    /** This launch is the viewer others hand off to. */
    record Primary(SingleInstance instance) implements Result {
    }

    /** No handoff either way (turned off, unsupported, or the running viewer didn't answer): start alone. */
    record Alone() implements Result {
    }

    private final FileChannel lockChannel;
    private final FileLock lock;
    private final ServerSocketChannel server;
    private final Path socket;
    private volatile boolean closed;

    private SingleInstance(FileChannel lockChannel, FileLock lock, ServerSocketChannel server, Path socket) {
        this.lockChannel = lockChannel;
        this.lock = lock;
        this.server = server;
        this.socket = socket;
    }

    /** {@link #start(Path, List)} unless the {@value #PROPERTY} property is {@code false}. */
    static Result start(Path dir, List<String> args, String property) {
        if ("false".equalsIgnoreCase(property)) return new Alone();
        return start(dir, args);
    }

    /**
     * Becomes the running viewer, or hands {@code args} (absolute paths, or arguments as given when
     * they are no path) to the one that is.
     */
    static Result start(Path dir, List<String> args) {
        Result result = attempt(dir, args, true);
        // the running viewer didn't take them: it may have been closing, in which case the lock is free now
        return result instanceof Alone ? attempt(dir, args, false) : result;
    }

    private static Result attempt(Path dir, List<String> args, boolean mayHandOff) {
        Path lockFile = dir.resolve("instance.lock");
        Path socket = dir.resolve("instance.sock");
        FileChannel channel = null;
        try {
            Files.createDirectories(dir);
            channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException e) {
                // held by this JVM (another viewer in the same process, as in tests): held all the same
                lock = null;
            }
            if (lock != null) {
                // the lock is ours, so a socket file here is a crashed viewer's
                Files.deleteIfExists(socket);
                ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
                server.bind(UnixDomainSocketAddress.of(socket));
                ownerOnly(socket);
                return new Primary(new SingleInstance(channel, lock, server, socket));
            }
            channel.close();
            channel = null;
            return mayHandOff && handOff(socket, args) ? new HandedOff() : new Alone();
        } catch (IOException | RuntimeException e) {
            // UnsupportedOperationException (no Unix-domain sockets), a path too long for one, a
            // read-only folder: the viewer runs as it did before this existed
            logger.log(Level.FINE, "No single-instance handoff", e);
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                    // nothing to keep
                }
            }
            return new Alone();
        }
    }

    // POSIX only; on Windows the user profile's ACLs keep others out
    private static void ownerOnly(Path socket) {
        try {
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // not a POSIX file system
        }
    }

    /** @return true when the running viewer took the arguments */
    private static boolean handOff(Path socket, List<String> args) {
        long deadline = System.currentTimeMillis() + connectRetryMillis;
        while (true) {
            try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                channel.connect(UnixDomainSocketAddress.of(socket));
                return send(channel, args);
            } catch (IOException e) {
                // not listening yet (it holds the lock but is still starting), or gone
                if (System.currentTimeMillis() >= deadline) {
                    logger.log(Level.FINE, "The running viewer didn't answer", e);
                    return false;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }

    private static boolean send(SocketChannel channel, List<String> args) throws IOException {
        // a blocking channel has no read timeout: closing it ends a wait for a viewer that won't answer
        Timer watchdog = new Timer("icepdf-handoff-timeout", true);
        watchdog.schedule(new TimerTask() {
            @Override
            public void run() {
                try {
                    channel.close();
                } catch (IOException ignored) {
                    // closing is the point
                }
            }
        }, handOffTimeoutMillis);
        try {
            DataOutputStream out = new DataOutputStream(Channels.newOutputStream(channel));
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            out.writeInt(args.size());
            for (String arg : args) out.writeUTF(arg);
            out.flush();
            int taken = new DataInputStream(Channels.newInputStream(channel)).read();
            return taken == 1;
        } finally {
            watchdog.cancel();
        }
    }

    /**
     * Takes handed-off arguments from now on, on a background thread, until {@link #close()}.
     * {@code receiver} gets each launch's arguments and returns whether it took them (it should
     * wait, briefly, for the FX thread); the launch starts alone when it didn't.
     */
    void listen(Predicate<List<String>> receiver) {
        Thread thread = new Thread(() -> accept(receiver), "icepdf-single-instance");
        thread.setDaemon(true);
        thread.start();
    }

    private void accept(Predicate<List<String>> receiver) {
        while (!closed) {
            try (SocketChannel channel = server.accept()) {
                List<String> args = read(channel);
                boolean taken = args != null && !closed && receiver.test(args);
                Channels.newOutputStream(channel).write(taken ? 1 : 0);
            } catch (IOException e) {
                if (!closed) logger.log(Level.FINE, "A handoff failed", e);
            }
        }
    }

    /** @return the arguments, or null for a connection that doesn't speak the protocol */
    static List<String> read(SocketChannel channel) throws IOException {
        DataInputStream in = new DataInputStream(Channels.newInputStream(channel));
        if (in.readInt() != MAGIC || in.readInt() != VERSION) return null;
        int count = in.readInt();
        if (count < 0 || count > MAX_ARGUMENTS) return null;
        List<String> args = new ArrayList<>(count);
        for (int i = 0; i < count; i++) args.add(in.readUTF());
        return args;
    }

    /** Stops taking handoffs; a launch from now on starts a viewer of its own. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            server.close();
            Files.deleteIfExists(socket);
            lock.release();
            lockChannel.close();
        } catch (IOException e) {
            logger.log(Level.FINE, "Closing the single-instance socket", e);
        }
    }
}
