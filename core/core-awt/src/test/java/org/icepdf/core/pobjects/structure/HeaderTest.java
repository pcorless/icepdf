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

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GH-732: finding the %PDF- header and the version after it.
 */
public class HeaderTest {

    private static ByteBuffer buffer(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.ISO_8859_1));
    }

    @Test
    public void aHeaderAtTheStart() {
        Header header = new Header();
        ByteBuffer parsed = header.parseHeader(buffer("%PDF-1.7\n%âã\n1 0 obj"));
        assertTrue(header.isVersionMarkerFound());
        assertEquals(1.7, header.getVersion());
        assertEquals(0, parsed.position());
        assertEquals('%', parsed.get(0));
    }

    @Test
    public void aHeaderAfterAPercentSign() {
        Header header = new Header();
        ByteBuffer parsed = header.parseHeader(buffer("%%PDF-1.6\n1 0 obj"));
        assertTrue(header.isVersionMarkerFound(), "the second % starts the marker");
        assertEquals(1.6, header.getVersion());
        assertEquals("%PDF-1.6", new String(bytes(parsed, 8), StandardCharsets.ISO_8859_1),
                "the stray % before it is cut off");
    }

    @Test
    public void junkBeforeTheHeaderIsCutOff() {
        Header header = new Header();
        ByteBuffer parsed = header.parseHeader(buffer("garbage\r\n%PDF-2.0\n1 0 obj"));
        assertTrue(header.isVersionMarkerFound());
        assertEquals(2.0, header.getVersion());
        assertEquals("%PDF-2.0", new String(bytes(parsed, 8), StandardCharsets.ISO_8859_1));
    }

    @Test
    public void noHeader() {
        Header header = new Header();
        ByteBuffer parsed = header.parseHeader(buffer("1 0 obj << /Type /Catalog >> endobj"));
        assertFalse(header.isVersionMarkerFound());
        assertEquals(1.0, header.getVersion());
        assertEquals('1', parsed.get(0), "nothing cut off a headerless file");
    }

    private static byte[] bytes(ByteBuffer buffer, int count) {
        byte[] out = new byte[count];
        buffer.duplicate().position(0).get(out);
        return out;
    }
}
