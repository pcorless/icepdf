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
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * GH-732: reading the startxref offset from the end of the file.
 */
public class TrailerTest {

    private static int startXref(String text) throws CrossReferenceStateException {
        ByteBuffer buffer = ByteBuffer.wrap(text.getBytes(StandardCharsets.ISO_8859_1));
        Trailer trailer = new Trailer();
        trailer.parseXrefOffset(buffer);
        assertEquals(0, buffer.position(), "the buffer's position is left alone");
        assertEquals(buffer.capacity(), buffer.limit());
        return trailer.getStartXref();
    }

    @Test
    public void theOffsetAfterStartxref() throws Exception {
        assertEquals(1234, startXref("%PDF-1.4\n...\ntrailer\n<< /Size 5 >>\nstartxref\n1234\n%%EOF\n"));
        assertEquals(1234, startXref("%PDF-1.4\r\ntrailer\r\n<< >>\r\nstartxref\r\n1234\r\n%%EOF\r\n"));
        assertEquals(77, startXref("%PDF-1.4\nstartxref 77 %%EOF"));
    }

    @Test
    public void theLatestRevisionsOffset() throws Exception {
        assertEquals(900, startXref("%PDF-1.4\nstartxref\n100\n%%EOF\nxref\n0 1\ntrailer\n<< /Prev 100 >>\n"
                + "startxref\n900\n%%EOF\n"));
    }

    @Test
    public void anEndMarkerThatsMissingOrWrong() throws Exception {
        assertEquals(1234, startXref("%PDF-1.4\nstartxref\n1234\n"), "no %%EOF");
        assertEquals(1234, startXref("%PDF-1.4\nstartxref\n1234\n%EOF\n"), "one %");
        // the old reader parsed everything between startxref and the end, so junk after the number threw a
        // NumberFormatException past the retry with a bigger window
        assertEquals(1234, startXref("%PDF-1.4\nstartxref\n1234\n\u0000\u0000garbage"), "junk after it");
    }

    @Test
    public void junkPastTheFirstKilobyte() throws Exception {
        String junk = "x".repeat(5000);
        assertEquals(42, startXref("%PDF-1.4\nstartxref\n42\n%%EOF\n" + junk));
    }

    @Test
    public void noUsableOffset() {
        assertThrows(CrossReferenceStateException.class, () -> startXref("%PDF-1.4\n1 0 obj << >> endobj\n"));
        assertThrows(CrossReferenceStateException.class, () -> startXref("%PDF-1.4\nstartxref\n%%EOF\n"));
        assertThrows(CrossReferenceStateException.class, () -> startXref("%PDF-1.4\nstartxref\n9999999999\n"),
                "past what an int holds");
    }
}
