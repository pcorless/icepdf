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

import org.icepdf.core.pobjects.Document;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.logging.FileHandler;
import java.util.logging.Formatter;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * The application's log file, for when the viewer is started from a menu and its console output
 * goes nowhere: {@code logs/viewer-0.log} in the viewer's folder ({@code ~/.icepdf/fx}).
 * <p>
 * Each run starts a new file and the runs before it move to {@code viewer-1.log} and
 * {@code viewer-2.log}; a file that reaches 1 MB rolls over the same way.  The level is INFO, or what
 * {@code -D}{@value #LEVEL_PROPERTY} names ({@code FINE}, {@code WARNING}...).  Nothing is installed
 * when the JVM was given its own logging configuration ({@code java.util.logging.config.file} or
 * {@code .class}): that one is the user's choice.  Only the application installs it; a program that
 * embeds the viewer keeps its own logging.
 */
final class LogFile {

    private static final Logger logger = Logger.getLogger(LogFile.class.getName());

    /** System property: the log's level, a {@link Level} name. */
    static final String LEVEL_PROPERTY = "org.icepdf.fx.viewer.logLevel";

    /** System property the installed log's path is published in, for the About box. */
    static final String FILE_PROPERTY = "org.icepdf.fx.viewer.logFile";

    static final int LIMIT_BYTES = 1024 * 1024;
    static final int COUNT = 3;

    private LogFile() {
    }

    /**
     * Logs to {@code logs/viewer-0.log} under {@code home}, from now on.
     *
     * @return the file, or null when nothing was installed (the JVM has its own configuration, or the
     * folder can't be written)
     */
    static Path install(Path home) {
        if (System.getProperty("java.util.logging.config.file") != null
                || System.getProperty("java.util.logging.config.class") != null) {
            return null;
        }
        Path dir = home.resolve("logs");
        try {
            Files.createDirectories(dir);
            // %g the generation; FileHandler adds a unique number of its own when a second viewer has the
            // file open (one started while the first didn't answer)
            FileHandler handler = new FileHandler(dir.resolve("viewer-%g.log").toString(), LIMIT_BYTES, COUNT, false);
            handler.setEncoding(StandardCharsets.UTF_8.name());
            handler.setFormatter(new LineFormatter());
            Level level = level(System.getProperty(LEVEL_PROPERTY));
            handler.setLevel(level);
            Logger root = Logger.getLogger("");
            // the console handler keeps its own level, so a finer file log doesn't flood the terminal
            if (level.intValue() < root.getLevel().intValue()) root.setLevel(level);
            root.addHandler(handler);
            Path file = dir.resolve("viewer-0.log");
            System.setProperty(FILE_PROPERTY, file.toString());
            logger.info(header());
            return file;
        } catch (IOException | RuntimeException e) {
            logger.log(Level.WARNING, "No log file in " + dir, e);
            return null;
        }
    }

    /** A {@link Level} name, or INFO for none or one that isn't a level. */
    static Level level(String name) {
        if (name == null || name.isBlank()) return Level.INFO;
        try {
            return Level.parse(name.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return Level.INFO;
        }
    }

    /** What a bug report needs to know about the run: versions and the system, no file names. */
    static String header() {
        return "icepdf viewer " + Document.getLibraryVersion()
                + ", Java " + System.getProperty("java.version") + " (" + System.getProperty("java.vendor") + ")"
                + ", " + System.getProperty("os.name") + " " + System.getProperty("os.version")
                + " " + System.getProperty("os.arch")
                + ", " + Locale.getDefault().toLanguageTag();
    }

    /** One line a record, {@code 2026-12-16 20:57:03.123 WARNING org.icepdf.Logger message}, then any stack trace. */
    static final class LineFormatter extends Formatter {

        private static final DateTimeFormatter TIME =
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

        @Override
        public String format(LogRecord record) {
            StringBuilder line = new StringBuilder(128)
                    .append(TIME.format(Instant.ofEpochMilli(record.getMillis())))
                    .append(' ').append(record.getLevel().getName())
                    .append(' ').append(record.getLoggerName())
                    .append(' ').append(formatMessage(record))
                    .append(System.lineSeparator());
            if (record.getThrown() != null) {
                StringWriter trace = new StringWriter();
                record.getThrown().printStackTrace(new PrintWriter(trace));
                line.append(trace);
            }
            return line.toString();
        }
    }
}
