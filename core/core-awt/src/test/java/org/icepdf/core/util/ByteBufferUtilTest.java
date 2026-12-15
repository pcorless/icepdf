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

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GH-732: the keyword searches the file-structure parsers share.
 */
public class ByteBufferUtilTest {

    private static ByteBuffer buffer(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    public void findStringRetriesTheByteThatBrokeAMatch() {
        // the second % fails against P, and is itself the start of the match
        ByteBuffer header = buffer("%%PDF-1.7\n");
        assertTrue(ByteBufferUtil.findString(header, bytes("%PDF-")));
        assertEquals(6, header.position(), "just past the keyword");

        ByteBuffer stream = buffer("data endendstream\nendobj");
        assertTrue(ByteBufferUtil.findString(stream, bytes("endstream")));
        assertEquals(17, stream.position());
    }

    @Test
    public void findStringNeedsTheWholeKeyword() {
        // the buffer ends one byte short of the keyword
        ByteBuffer cut = buffer("1 0 obj << >> endob");
        assertFalse(ByteBufferUtil.findString(cut, bytes("endobj")));
        assertEquals(cut.limit(), cut.position(), "left at the end, as callers expect");
    }

    @Test
    public void findStringStartsAtThePosition() {
        ByteBuffer two = buffer("xref xref");
        two.position(1);
        assertTrue(ByteBufferUtil.findString(two, bytes("xref")));
        assertEquals(9, two.position(), "the second, as the first starts before the position");
    }

    @Test
    public void findReverseStringRetriesTheByteThatBrokeAMatch() {
        // scanning back, the second f fails against e and is itself the end of the match
        ByteBuffer text = buffer("endobjj xreff");
        assertEquals(8, ByteBufferUtil.findReverseString(text, text.limit(), 0, bytes("xref")));
        assertEquals(0, ByteBufferUtil.findReverseString(text, 8, 0, bytes("endobj")));
    }

    @Test
    public void findReverseStringFindsTheLastWithinItsRange() {
        ByteBuffer text = buffer("trailer 1 trailer 2 trailer");
        assertEquals(20, ByteBufferUtil.findReverseString(text, text.limit(), 0, bytes("trailer")));
        assertEquals(20, text.position());
        assertEquals(10, ByteBufferUtil.findReverseString(text, 20, 0, bytes("trailer")), "ends before 20");
        assertEquals(10, ByteBufferUtil.findReverseString(text, 26, 0, bytes("trailer")),
                "the last one runs past 26");
        assertEquals(20, ByteBufferUtil.findReverseString(text, 20, 11, bytes("trailer")),
                "none starts at 11 or later: the start is returned");
        assertEquals(20, text.position());
    }

    @Test
    public void aTokenStandsAlone() {
        ByteBuffer text = buffer("startxref\n123\n%%EOF");
        assertEquals(-1, ByteBufferUtil.lastIndexOfToken(text, 0, text.limit(), bytes("xref")),
                "the end of startxref");
        assertEquals(0, ByteBufferUtil.lastIndexOfToken(text, 0, text.limit(), bytes("startxref")));

        ByteBuffer both = buffer("startxref\n9\n%%EOF\nxref\n0 1");
        assertEquals(18, ByteBufferUtil.lastIndexOfToken(both, 0, both.limit(), bytes("xref")));
        ByteBuffer ahead = buffer("startxref\n9\n%%EOF\nxref\n0 1");
        assertTrue(ByteBufferUtil.findToken(ahead, bytes("xref")));
        assertEquals(22, ahead.position(), "past the table's keyword, not startxref's");

        ByteBuffer word = buffer("(trailer) trailers");
        assertEquals(1, ByteBufferUtil.lastIndexOfToken(word, 0, word.limit(), bytes("trailer")),
                "delimiters either side make a token; a longer word doesn't");
        ByteBuffer none = buffer("startxref");
        assertFalse(ByteBufferUtil.findToken(none, bytes("xref")));
        assertEquals(none.limit(), none.position());
    }
}
