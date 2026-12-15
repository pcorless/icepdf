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
package org.icepdf.core.util;

import org.icepdf.core.io.source.DocumentSource;
import org.icepdf.core.io.source.HintTables;
import org.icepdf.core.io.source.LinearizationParameters;
import org.icepdf.core.pobjects.Name;
import org.icepdf.core.pobjects.PObject;
import org.icepdf.core.pobjects.Reference;
import org.icepdf.core.pobjects.Stream;
import org.icepdf.core.pobjects.structure.CrossReferenceEntry;
import org.icepdf.core.pobjects.structure.CrossReferenceUsedEntry;
import org.icepdf.core.pobjects.structure.exceptions.ObjectStateException;
import org.icepdf.core.util.parser.object.Parser;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Finds and reads a linearized file's hint tables for {@link Library#getHintTables()} (GH-707): the
 * linearization parameters at the start of the file, the hint stream {@code /H} points at, and its overflow
 * part, checked against the cross-reference by {@link HintTables#read}.
 */
final class HintTablesReader {

    private static final Logger logger = Logger.getLogger(HintTablesReader.class.getName());

    private static final Name HINT_SHARED_KEY = new Name("S");

    private HintTablesReader() {
    }

    /**
     * @return the tables, or null for a file that isn't linearized, was changed after it was, or whose tables
     * can't be read or don't hold together
     */
    static HintTables read(Library library) {
        DocumentSource source = library.getDocumentSource();
        try {
            if (source.getBase() != 0) {
                return null; // junk before the header: the hints' offsets would all be off by it
            }
            ByteBuffer buffer = source.getBuffer().duplicate();
            int length = buffer.capacity();
            source.ensure(0, LinearizationParameters.SEARCH);
            byte[] head = new byte[Math.min(length, LinearizationParameters.SEARCH)];
            buffer.position(0);
            buffer.get(head);
            LinearizationParameters parameters = LinearizationParameters.read(head);
            if (parameters == null || !parameters.isCurrent(length) || parameters.getHints() == null) {
                return null;
            }
            long[] h = parameters.getHints();
            Stream primary = hintStream(library, h[0], length);
            if (primary == null) {
                return null;
            }
            byte[] hints = primary.getDecodedStreamBytes();
            if (h.length == 4) {
                Stream overflow = hintStream(library, h[2], length);
                if (overflow == null) {
                    return null;
                }
                byte[] more = overflow.getDecodedStreamBytes();
                byte[] joined = Arrays.copyOf(hints, hints.length + more.length);
                System.arraycopy(more, 0, joined, hints.length, more.length);
                hints = joined;
            }
            Object shared = primary.getEntries().get(HINT_SHARED_KEY);
            if (!(shared instanceof Number)) {
                return null;
            }
            HintTables tables = HintTables.read(hints, ((Number) shared).intValue(), parameters,
                    number -> uncompressedOffset(library, number));
            if (tables == null) {
                logger.fine(() -> "Hint tables don't hold together" + library.originSuffix());
            }
            return tables;
        } catch (IOException | ObjectStateException | RuntimeException e) {
            logger.log(Level.FINE, e, () -> "Hint tables not read" + library.originSuffix());
            return null;
        }
    }

    /** @return where the cross-reference has object {@code number} 0, or -1 when it's compressed or missing */
    private static long uncompressedOffset(Library library, int number) {
        CrossReferenceEntry entry = library.findEntry(new Reference(number, 0));
        return entry instanceof CrossReferenceUsedEntry
                ? ((CrossReferenceUsedEntry) entry).getFilePositionOfObject() : -1;
    }

    private static Stream hintStream(Library library, long offset, int length)
            throws IOException, ObjectStateException {
        if (offset <= 0 || offset >= length) {
            return null;
        }
        PObject object = new Parser(library).getPObject(library.getDocumentSource().getBuffer().duplicate(),
                (int) offset);
        return object != null && object.getObject() instanceof Stream ? (Stream) object.getObject() : null;
    }
}
