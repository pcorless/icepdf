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
package org.icepdf.core.io.source;

import org.icepdf.core.pobjects.Document;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GH-707: the hint tables, checked against what qpdf --show-linearization prints for the same files. Across the
 * 1,395 linearized files in the QA corpus whose tables qpdf reads, these agree with qpdf's on every page and
 * shared group but one file's, which has a page of length 0 and is refused.
 */
public class HintTablesTest {

    private static final String MANUAL = "/updater/DSCP73_om_en.pdf";
    private static final String MAGAZINE = "/updater/CineplexMagazine-2020.pdf";
    private static final Pattern OBJECT_HEADER = Pattern.compile("\\A\\s*\\d+\\s+\\d+\\s+obj");

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = HintTablesTest.class.getResourceAsStream(name)) {
            return in.readAllBytes();
        }
    }

    private static HintTables tables(byte[] bytes) throws Exception {
        Document document = new Document();
        try {
            document.setByteArray(bytes, 0, bytes.length, "linearized.pdf");
            return document.getCatalog().getLibrary().getHintTables();
        } finally {
            document.dispose();
        }
    }

    /** Every page, and every shared group with a range of its own, starts at an object. */
    private static void assertStartsAtObjects(HintTables tables, byte[] bytes) {
        for (int page = 0; page < tables.getPageCount(); page++) {
            assertObjectAt(bytes, tables.getPageStart(page), "page " + page);
        }
        for (int group = 0; group < tables.getSharedGroupCount(); group++) {
            if (tables.getGroupStart(group) >= 0) {
                assertObjectAt(bytes, tables.getGroupStart(group), "shared group " + group);
            }
        }
    }

    private static void assertObjectAt(byte[] bytes, long offset, String what) {
        String text = new String(bytes, (int) offset, (int) Math.min(40, bytes.length - offset),
                StandardCharsets.ISO_8859_1);
        assertTrue(OBJECT_HEADER.matcher(text).find(), what + " at " + offset + ": " + text);
    }

    @Test
    public void theManualsTablesAreQpdfs() throws Exception {
        byte[] bytes = resource(MANUAL);
        HintTables tables = tables(bytes);
        assertNotNull(tables);
        assertEquals(132, tables.getPageCount());
        // qpdf: first_page_offset 8877, after the hint stream at 3744 (5133 long), so already where it is
        assertEquals(8877, tables.getPageStart(0));
        assertEquals(137, tables.getPageObjectCount(0));
        assertEquals(37732, tables.getPageLength(0));
        assertEquals(37441, tables.getContentLength(0));
        assertEquals(8877 + 37732, tables.getPageStart(1));
        assertEquals(21, tables.getPageObjectCount(1));
        assertEquals(22907, tables.getPageLength(1));
        assertEquals(224, tables.getPageSharedGroups(1).length);
        assertArrayEquals(new int[]{110, 417, 109, 268, 267, 269, 270, 266},
                Arrays.copyOf(tables.getPageSharedGroups(1), 8));
        assertEquals(3085817, tables.getPageStart(131));
        assertEquals(7620, tables.getPageLength(131));
        assertArrayEquals(new int[]{111, 108, 555, 130, 556}, tables.getPageSharedGroups(131));

        assertEquals(1340, tables.getFirstSharedObject());
        assertEquals(137, tables.getSharedFirstPage());
        assertEquals(557, tables.getSharedGroupCount());
        assertEquals(-1, tables.getGroupStart(0), "a group of the first page's comes with that section");
        assertEquals(3093437, tables.getGroupStart(137));
        assertEquals(409, tables.getGroupLength(137));
        assertEquals(2680, tables.getGroupLength(556));
        assertTrue(tables.getGroupStart(556) + 2680 <= bytes.length);
        assertStartsAtObjects(tables, bytes);
    }

    @Test
    public void theMagazinesTablesAreQpdfs() throws Exception {
        byte[] bytes = resource(MAGAZINE);
        HintTables tables = tables(bytes);
        assertNotNull(tables);
        assertEquals(54, tables.getPageCount());
        assertEquals(2537, tables.getPageStart(0));
        assertEquals(108431, tables.getPageLength(0));
        assertEquals(15, tables.getPageObjectCount(1));
        assertEquals(85601, tables.getPageLength(1));
        assertArrayEquals(new int[]{150, 1, 3, 6, 4}, tables.getPageSharedGroups(1));
        assertEquals(7890570, tables.getPageStart(53));
        assertArrayEquals(new int[]{1, 150, 153, 3, 24, 4}, tables.getPageSharedGroups(53));
        assertEquals(3039, tables.getFirstSharedObject());
        assertEquals(6, tables.getSharedFirstPage());
        assertEquals(154, tables.getSharedGroupCount());
        // qpdf says 7982520: this writer left the hint stream in the shared section's offset, 1855 too far on,
        // and the cross-reference has object 3039 at 7980665
        assertEquals(3039, tables.getGroupFirstObject(6));
        assertEquals(7980665, tables.getGroupStart(6));
        assertEquals(27142, tables.getGroupLength(6));
        assertStartsAtObjects(tables, bytes);
    }

    @Test
    public void aFileChangedAfterItWasLinearizedHasNoTables() throws Exception {
        byte[] linearized = resource(MAGAZINE);
        byte[] updated = Arrays.copyOf(linearized, linearized.length + 11);
        System.arraycopy("\n% updated\n".getBytes(StandardCharsets.ISO_8859_1), 0, updated, linearized.length, 11);
        assertNull(tables(updated), "its length isn't /L");
    }

    @Test
    public void aFileThatIsntLinearizedHasNoTables() throws Exception {
        assertNull(tables(resource("/updater/annotation_popup.pdf")));
    }

    // synthetic tables: two pages, three shared groups, one of them the first page's

    private static final LinearizationParameters PARAMETERS = LinearizationParameters.read(
            "%PDF-1.7\n1 0 obj\n<< /Linearized 1 /L 10000 /H [ 100 50 ] /O 5 /E 400 /N 2 /T 9000 >>\n"
                    .getBytes(StandardCharsets.ISO_8859_1));

    /** Writes big-endian bit fields, most significant bit first, as the hint tables are. */
    private static final class BitWriter {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private int current;
        private int used;

        BitWriter write(long value, int bits) {
            for (int i = bits - 1; i >= 0; i--) {
                current = (current << 1) | (int) ((value >>> i) & 1);
                if (++used == 8) {
                    out.write(current);
                    current = 0;
                    used = 0;
                }
            }
            return this;
        }

        BitWriter align() {
            while (used != 0) {
                write(0, 1);
            }
            return this;
        }

        int size() {
            return out.size();
        }

        byte[] bytes() {
            align();
            return out.toByteArray();
        }
    }

    /**
     * @param secondGroupLength the length of the last shared group, which starts at 9000 in a file of 10000
     * @param secondPageId      the shared group the second page uses
     * @return the hint stream, and where its shared object table starts
     */
    private static Object[] hintStream(long secondGroupLength, int secondPageId) {
        BitWriter w = new BitWriter();
        // F.4.1: least objects 2, first page at 200 (past the hint stream at 100, so 250 in the file), 4 bits of
        // object count delta, least length 100, 8 bits of delta, content offsets/lengths 0 + 8 bits, 2 bits of
        // shared count, 2 bits of identifier, 0 bits of numerator, denominator 1
        w.write(2, 32).write(200, 32).write(4, 16).write(100, 32).write(8, 16)
                .write(0, 32).write(0, 16).write(0, 32).write(8, 16).write(2, 16).write(2, 16).write(0, 16)
                .write(1, 16);
        w.write(1, 4).write(3, 4).align();             // objects: 3 and 5
        w.write(50, 8).write(20, 8).align();           // lengths: 150 and 120
        w.write(1, 2).write(1, 2).align();             // one shared group each
        w.write(0, 2).write(secondPageId, 2).align();  // page 0 uses group 0, page 1 group secondPageId
        w.align();                                     // numerators: 0 bits
        w.align();                                     // content offsets: 0 bits
        w.write(90, 8).write(70, 8).align();           // content lengths
        int shared = w.size();
        // F.5.1: first shared object 20 at 8900 (9950 in the file), 1 group in the first page's section, 3 in
        // all, 0 bits of object count, least group length 100, 16 bits of delta
        w.write(20, 32).write(8900, 32).write(1, 32).write(3, 32).write(0, 16).write(100, 32).write(16, 16);
        w.write(0, 16).write(0, 16).write(secondGroupLength - 100, 16).align();
        w.write(0, 3).align();                         // no signatures
        return new Object[]{w.bytes(), shared};
    }

    @Test
    public void syntheticTablesAreReadAndPlaced() {
        Object[] stream = hintStream(140, 2);
        HintTables tables = HintTables.read((byte[]) stream[0], (int) stream[1], PARAMETERS, null);
        assertNotNull(tables);
        assertEquals(2, tables.getPageCount());
        assertEquals(250, tables.getPageStart(0), "past the 50-byte hint stream");
        assertEquals(150, tables.getPageLength(0));
        assertEquals(3, tables.getPageObjectCount(0));
        assertEquals(400, tables.getPageStart(1));
        assertEquals(120, tables.getPageLength(1));
        assertEquals(5, tables.getPageObjectCount(1));
        assertEquals(70, tables.getContentLength(1));
        assertArrayEquals(new int[]{2}, tables.getPageSharedGroups(1));
        assertEquals(20, tables.getFirstSharedObject());
        assertEquals(-1, tables.getGroupStart(0));
        assertEquals(8950, tables.getGroupStart(1));
        assertEquals(9050, tables.getGroupStart(2));
        assertEquals(140, tables.getGroupLength(2));
        assertEquals(1, tables.getGroupObjectCount(2));
    }

    @Test
    public void sharedGroupsArePlacedWhereTheCrossReferenceHasThem() {
        Object[] stream = hintStream(140, 2);
        // the table says 8950 and 9050; the cross-reference has the groups' first objects, 20 and 21, 50 earlier,
        // as a writer that didn't take the hint stream out of the shared section's offset leaves them
        HintTables tables = HintTables.read((byte[]) stream[0], (int) stream[1], PARAMETERS,
                number -> number == 20 ? 8900 : -1);
        assertNotNull(tables);
        assertEquals(20, tables.getGroupFirstObject(1));
        assertEquals(21, tables.getGroupFirstObject(2));
        assertEquals(-1, tables.getGroupFirstObject(0));
        assertEquals(8900, tables.getGroupStart(1), "where the cross-reference has object 20");
        assertEquals(9000, tables.getGroupStart(2), "object 21 isn't placed: moved as far as the group before");
        HintTables both = HintTables.read((byte[]) stream[0], (int) stream[1], PARAMETERS,
                number -> number == 20 ? 8900 : number == 21 ? 9500 : -1);
        assertEquals(9500, both.getGroupStart(2));
    }

    @Test
    public void laterPagesAreMovedWhenTheCrossReferenceAgreesOnHowFar() {
        Object[] stream = hintStream(140, 2);
        // page 1's first object is object 1: the table has it at 400, the file at 430
        HintTables moved = HintTables.read((byte[]) stream[0], (int) stream[1], PARAMETERS,
                number -> number == 1 ? 430 : -1);
        assertEquals(250, moved.getPageStart(0), "the first page is placed by its section");
        assertEquals(430, moved.getPageStart(1));
        HintTables kept = HintTables.read((byte[]) stream[0], (int) stream[1], PARAMETERS,
                number -> number == 1 ? 400 : -1);
        assertEquals(400, kept.getPageStart(1));
    }

    @Test
    public void aPageIsWhereHintedWhenTheCrossReferenceAgrees() {
        Object[] stream = hintStream(140, 2);
        byte[] hints = (byte[]) stream[0];
        int shared = (int) stream[1];
        HintTables unchecked = HintTables.read(hints, shared, PARAMETERS, null);
        assertTrue(unchecked.isPageWhereHinted(0) && unchecked.isPageWhereHinted(1), "nothing to check against");
        // the first page's object, /O 5, may lie anywhere in its section (250 to 400); page 1 opens with object 1
        HintTables agrees = HintTables.read(hints, shared, PARAMETERS, number -> number == 5 ? 320 : -1);
        assertTrue(agrees.isPageWhereHinted(0));
        assertTrue(agrees.isPageWhereHinted(1), "object 1 not placed: taken as where the table says");
        HintTables outside = HintTables.read(hints, shared, PARAMETERS, number -> number == 5 ? 600 : -1);
        assertFalse(outside.isPageWhereHinted(0), "the page object lies outside the first page's section");
        assertTrue(outside.isPageWhereHinted(1));
    }

    @Test
    public void aSharedGroupPastTheEndIsDroppedAndThePagesKept() {
        Object[] stream = hintStream(5000, 2);
        HintTables tables = HintTables.read((byte[]) stream[0], (int) stream[1], PARAMETERS, null);
        assertNotNull(tables);
        assertEquals(8950, tables.getGroupStart(1));
        assertEquals(-1, tables.getGroupStart(2), "runs past the end of the file");
        assertEquals(400, tables.getPageStart(1));
    }

    @Test
    public void tablesThatDontHoldTogetherAreRefused() {
        Object[] unknownGroup = hintStream(140, 3);
        assertNull(HintTables.read((byte[]) unknownGroup[0], (int) unknownGroup[1], PARAMETERS, null),
                "a page uses a shared group that isn't there");
        byte[] whole = (byte[]) hintStream(140, 2)[0];
        int shared = (int) hintStream(140, 2)[1];
        assertNull(HintTables.read(Arrays.copyOf(whole, whole.length - 4), shared, PARAMETERS, null), "cut short");
        assertNull(HintTables.read(Arrays.copyOf(whole, 20), 0, PARAMETERS, null), "cut short in the header");
        assertNull(HintTables.read(whole, whole.length + 1, PARAMETERS, null), "shared table past the end");
        assertNull(HintTables.read(null, 0, PARAMETERS, null));
        LinearizationParameters noHints = LinearizationParameters.read(
                "%PDF-1.7\n1 0 obj\n<< /Linearized 1 /L 10000 /E 400 /N 2 >>\n"
                        .getBytes(StandardCharsets.ISO_8859_1));
        assertNull(HintTables.read(whole, shared, noHints, null), "no /H");
    }

    @Test
    public void hugeCountsAreRefusedBeforeAnythingIsAllocated() {
        BitWriter w = new BitWriter();
        // a page offset header asking for 32-bit counts of shared objects on every page
        w.write(1, 32).write(0, 32).write(0, 16).write(1, 32).write(0, 16).write(0, 32).write(0, 16)
                .write(0, 32).write(0, 16).write(32, 16).write(0, 16).write(0, 16).write(1, 16);
        w.write(0xFFFFFFFFL, 32).write(0xFFFFFFFFL, 32).align();
        int shared = w.size();
        w.write(1, 32).write(0, 32).write(0, 32).write(2, 32).write(0, 16).write(1, 32).write(0, 16);
        byte[] stream = w.bytes();
        assertNull(HintTables.read(stream, shared, PARAMETERS, null));
        LinearizationParameters manyPages = LinearizationParameters.read(
                "%PDF-1.7\n1 0 obj\n<< /Linearized 1 /L 10000 /H [ 100 50 ] /E 400 /N 999999999 >>\n"
                        .getBytes(StandardCharsets.ISO_8859_1));
        assertNull(HintTables.read(stream, shared, manyPages, null), "more pages than any table holds");
    }
}
