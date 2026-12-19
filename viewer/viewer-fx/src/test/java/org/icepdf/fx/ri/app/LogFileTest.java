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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class LogFileTest {

    @TempDir
    Path home;

    private final Logger root = Logger.getLogger("");
    private final List<Handler> before = Arrays.asList(root.getHandlers());
    private final Level rootLevel = root.getLevel();

    @AfterEach
    void restoreLogging() {
        for (Handler handler : root.getHandlers()) {
            if (!before.contains(handler)) {
                root.removeHandler(handler);
                handler.close();
            }
        }
        root.setLevel(rootLevel);
        System.clearProperty(LogFile.FILE_PROPERTY);
        System.clearProperty(LogFile.LEVEL_PROPERTY);
    }

    @DisplayName("records go to logs/viewer-0.log after a header, with their stack traces; the path is published")
    @Test
    void logs() throws Exception {
        Path file = LogFile.install(home);
        assertEquals(home.resolve("logs/viewer-0.log"), file);
        assertEquals(file.toString(), System.getProperty(LogFile.FILE_PROPERTY));

        Logger.getLogger("org.icepdf.test").log(Level.WARNING, "it broke: \u00e9", new IllegalStateException("cause"));
        Logger.getLogger("org.icepdf.test").fine("not at INFO");
        for (Handler handler : root.getHandlers()) handler.flush();

        String log = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(log.contains("INFO org.icepdf.fx.ri.app.LogFile icepdf viewer "), log);
        assertTrue(log.contains("WARNING org.icepdf.test it broke: \u00e9"), log);
        assertTrue(log.contains("java.lang.IllegalStateException: cause"), log);
        assertFalse(log.contains("not at INFO"), log);
    }

    @DisplayName("each run starts a new file; the one before moves to viewer-1.log")
    @Test
    void rollsPerRun() throws Exception {
        Path file = LogFile.install(home);
        Logger.getLogger("org.icepdf.test").warning("first run");
        restoreLogging();

        LogFile.install(home);
        Logger.getLogger("org.icepdf.test").warning("second run");
        for (Handler handler : root.getHandlers()) handler.flush();

        assertTrue(Files.readString(file).contains("second run"));
        assertFalse(Files.readString(file).contains("first run"));
        assertTrue(Files.readString(home.resolve("logs/viewer-1.log")).contains("first run"));
    }

    @DisplayName("the level comes from the property; a bad or missing one is INFO")
    @Test
    void levels() {
        assertEquals(Level.FINE, LogFile.level("fine"));
        assertEquals(Level.WARNING, LogFile.level(" WARNING "));
        assertEquals(Level.INFO, LogFile.level("loud"));
        assertEquals(Level.INFO, LogFile.level(null));
    }

    @DisplayName("a JVM given its own logging configuration keeps it")
    @Test
    void ownConfiguration() {
        System.setProperty("java.util.logging.config.file", home.resolve("mine.properties").toString());
        try {
            assertNull(LogFile.install(home));
            assertFalse(Files.exists(home.resolve("logs")));
        } finally {
            System.clearProperty("java.util.logging.config.file");
        }
    }
}
