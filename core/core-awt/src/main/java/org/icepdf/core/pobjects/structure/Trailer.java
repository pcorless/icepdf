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
package org.icepdf.core.pobjects.structure;


import org.icepdf.core.pobjects.structure.exceptions.CrossReferenceStateException;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The trailer of a PDF file enables a conforming reader to quickly find the cross-reference table and certain special
 * objects. Conforming readers should read a PDF file from its end. The last line of the file shall contain only the
 * end-of-file marker, %%EOF. The two preceding lines shall contain, one per line and in order, the keyword startxref
 * and the byte offset in the decoded stream from the beginning of the file to the beginning of the xref keyword in
 * the last cross-reference section. The startxref line shall be preceded by the trailer dictionary, consisting of the
 * keyword trailer followed by a series of key-value pairs enclosed in double angle brackets (<<…>>)
 * (using LESS-THAN SIGNs (3Ch) and GREATER-THAN SIGNs (3Eh)). Thus, the trailer has the following overall structure:
 * <pre>
 *  trailer
 *        << key1 value1
 *           key2 value2
 *           …
 *           keyn valuen
 *         >>
 *        startxref
 * Byte_offset_of_last_cross-reference_section
 * %%EOF
 * </pre>
 */
public class Trailer {
    // the keyword and the offset after it; the %%EOF that should follow isn't needed, as some files end without it
    // or with junk after it
    private static final Pattern START_XREF = Pattern.compile("(?<![A-Za-z])startxref\\s+(\\d{1,10})(?!\\d)");

    private boolean usingCrossReferenceStreams;
    private boolean usingCrossReferenceHybridStream;
    private int startXref;
    private boolean lazyInitializationFailed;

    public void parseXrefOffset(ByteBuffer byteBuffer) throws CrossReferenceStateException {
        try {
            // the last kilobyte first: startxref is in the last few lines of all but a file with junk after its end
            parseXrefOffset(byteBuffer, Math.min(byteBuffer.limit(), 1028));
        } catch (CrossReferenceStateException e) {
            int limit = byteBuffer.limit();
            // must be lots of garbage at the end of file, so lets search further into the file.
            if (limit > 32000) {
                parseXrefOffset(byteBuffer, 32000);
            } else {
                parseXrefOffset(byteBuffer, byteBuffer.limit());
            }
        }
    }

    /**
     * Reads the offset after the last startxref in the file's last {@code bufferSize} bytes: the latest revision's.
     * Leaves the buffer's position and limit alone.
     */
    private void parseXrefOffset(ByteBuffer byteBuffer, int bufferSize) throws CrossReferenceStateException {
        int end = byteBuffer.limit();
        int start = Math.max(0, end - bufferSize);
        byte[] tail = new byte[end - start];
        ByteBuffer view = byteBuffer.duplicate();
        view.position(start);
        view.get(tail);
        Matcher matcher = START_XREF.matcher(new String(tail, StandardCharsets.ISO_8859_1));
        String offset = null;
        while (matcher.find()) {
            offset = matcher.group(1);
        }
        if (offset == null) {
            throw new CrossReferenceStateException();
        }
        long value = Long.parseLong(offset);
        if (value > Integer.MAX_VALUE) {
            throw new CrossReferenceStateException();
        }
        startXref = (int) value;
    }

    public int getStartXref() {
        return startXref;
    }

    public boolean isLazyInitializationFailed() {
        return lazyInitializationFailed;
    }

    public void setLazyInitializationFailed(boolean lazyInitializationFailed) {
        this.lazyInitializationFailed = lazyInitializationFailed;
    }

    public boolean isUsingCrossReferenceStreams() {
        return usingCrossReferenceStreams;
    }

    public boolean isUsingCrossReferenceHybridStream() {
        return usingCrossReferenceHybridStream;
    }
}