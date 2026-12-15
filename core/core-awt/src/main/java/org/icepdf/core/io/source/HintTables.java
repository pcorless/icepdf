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

import java.util.Arrays;
import java.util.function.IntToLongFunction;

/**
 * A linearized file's page offset and shared object hint tables (ISO 32000-1 Annex F.4 and F.5), decoded from the
 * hint stream: where each page's objects lie in the file, and which shared object groups each page uses (GH-707).
 * With them a page can be fetched in one request for its range and its shared groups' ranges, rather than found
 * object by object.
 * <p>
 * The tables are bit-packed, and in practice often a little wrong. Reading checks what can be checked from the
 * tables alone (counts within reason, every range inside the file, pages in order, shared identifiers that exist)
 * and gives null for tables that fail; a caller still checks a page's range against the cross-reference before
 * trusting it, as a hint is only a hint.
 * <p>
 * Offsets in the tables are written as if the primary hint stream weren't in the file; those here are where the
 * bytes really are ({@link #adjust}).
 */
public final class HintTables {

    /** More pages, or shared groups, than this and the table is taken for damaged. */
    static final int MAX_ENTRIES = 1 << 20;

    private final long[] pageStarts;
    private final long[] pageLengths;
    private final int[] pageObjectCounts;
    private final int[][] pageSharedGroups;
    private final long[] contentOffsets;
    private final long[] contentLengths;
    private final int firstSharedObject;
    private final int sharedFirstPage;
    private final long[] groupStarts;
    private final long[] groupLengths;
    private final int[] groupObjectCounts;
    private final int[] groupFirstObjects;
    private final int[] pageFirstObjects;
    // set by read, once the first page's object is known: whether the cross-reference agrees with each page's start
    private boolean[] pagesWhereHinted;

    private HintTables(long[] pageStarts, long[] pageLengths, int[] pageObjectCounts, int[][] pageSharedGroups,
                       long[] contentOffsets, long[] contentLengths, int firstSharedObject, int sharedFirstPage,
                       long[] groupStarts, long[] groupLengths, int[] groupObjectCounts, int[] groupFirstObjects,
                       int[] pageFirstObjects) {
        this.pageStarts = pageStarts;
        this.pageLengths = pageLengths;
        this.pageObjectCounts = pageObjectCounts;
        this.pageSharedGroups = pageSharedGroups;
        this.contentOffsets = contentOffsets;
        this.contentLengths = contentLengths;
        this.firstSharedObject = firstSharedObject;
        this.sharedFirstPage = sharedFirstPage;
        this.groupStarts = groupStarts;
        this.groupLengths = groupLengths;
        this.groupObjectCounts = groupObjectCounts;
        this.groupFirstObjects = groupFirstObjects;
        this.pageFirstObjects = pageFirstObjects;
    }

    /**
     * @param hints        the decoded hint stream: the primary's, then the overflow's when there is one
     * @param sharedOffset where the shared object hint table starts in it, the stream's {@code /S}
     * @param parameters   the file's linearization parameters: {@code /N}, {@code /H}, {@code /L}
     * @param objectOffset where the cross-reference has an object, by its number; -1 when it doesn't, or the
     *                     object is in an object stream. Null to take the tables' offsets as they are.
     * @return the tables, or null when they can't be read or don't hold together
     */
    public static HintTables read(byte[] hints, int sharedOffset, LinearizationParameters parameters,
                                  IntToLongFunction objectOffset) {
        long[] h = parameters.getHints();
        int pages = parameters.getPageCount();
        long fileLength = parameters.getLength();
        if (hints == null || h == null || pages <= 0 || pages > MAX_ENTRIES || sharedOffset < 0
                || sharedOffset > hints.length) {
            return null;
        }
        try {
            HintTables tables = read(hints, sharedOffset, pages, h[0], h[1], fileLength, objectOffset);
            if (tables != null) {
                tables.pageFirstObjects[0] = parameters.getFirstPageObject();
                tables.pagesWhereHinted = tables.placePages(objectOffset);
            }
            return tables;
        } catch (IndexOutOfBoundsException | IllegalStateException e) {
            return null; // ran off the end of the stream, or a field out of range
        }
    }

    private static HintTables read(byte[] hints, int sharedOffset, int pages, long hintOffset, long hintLength,
                                   long fileLength, IntToLongFunction objectOffset) {
        // F.4.1, the page offset hint table's header
        Bits in = new Bits(hints, 0);
        long leastObjects = in.read(32);
        long firstPageLocation = in.read(32);
        int objectsBits = in.width();
        long leastPageLength = in.read(32);
        int pageLengthBits = in.width();
        long leastContentOffset = in.read(32);
        int contentOffsetBits = in.width();
        long leastContentLength = in.read(32);
        int contentLengthBits = in.width();
        int sharedCountBits = in.width();
        int sharedIdBits = in.width();
        int numeratorBits = in.width();
        in.read(16); // the denominator: fractional positions aren't used

        // F.5.1, the shared object hint table's header, read first: its count bounds the pages' lists
        Bits shares = new Bits(hints, sharedOffset);
        int firstSharedObject = toInt(shares.read(32));
        long firstSharedLocation = shares.read(32);
        int sharedFirstPage = toInt(shares.read(32));
        int sharedTotal = toInt(shares.read(32));
        int groupObjectsBits = shares.width();
        long leastGroupLength = shares.read(32);
        int groupLengthBits = shares.width();
        if (sharedTotal > MAX_ENTRIES || sharedFirstPage > sharedTotal) {
            throw new IllegalStateException("shared object counts");
        }
        long sharedReferences = 0;

        // F.4.2, one item for every page, then the next item, each list from a byte boundary
        int[] objectCounts = new int[pages];
        for (int i = 0; i < pages; i++) {
            objectCounts[i] = toInt(leastObjects + in.read(objectsBits));
        }
        in.align();
        long[] lengths = new long[pages];
        for (int i = 0; i < pages; i++) {
            lengths[i] = leastPageLength + in.read(pageLengthBits);
        }
        in.align();
        int[] sharedCounts = new int[pages];
        for (int i = 0; i < pages; i++) {
            sharedCounts[i] = toInt(in.read(sharedCountBits));
            sharedReferences += sharedCounts[i];
            // a page uses each group once at most; a field of no bits takes no space, so bound them here
            if (sharedCounts[i] > sharedTotal || sharedReferences > MAX_ENTRIES * 4L) {
                throw new IllegalStateException("shared references");
            }
        }
        in.align();
        int[][] shared = new int[pages][];
        for (int i = 0; i < pages; i++) {
            shared[i] = new int[sharedCounts[i]];
            for (int j = 0; j < sharedCounts[i]; j++) {
                shared[i][j] = toInt(in.read(sharedIdBits));
            }
        }
        in.align();
        for (int i = 0; i < pages; i++) {
            for (int j = 0; j < sharedCounts[i]; j++) {
                in.read(numeratorBits);
            }
        }
        in.align();
        long[] contentOffsets = new long[pages];
        for (int i = 0; i < pages; i++) {
            contentOffsets[i] = leastContentOffset + in.read(contentOffsetBits);
        }
        in.align();
        long[] contentLengths = new long[pages];
        for (int i = 0; i < pages; i++) {
            contentLengths[i] = leastContentLength + in.read(contentLengthBits);
        }

        // F.5.2 (the header was read above): group lengths, signature flags, signatures, object counts; each list from a byte boundary
        long[] groupLengths = new long[sharedTotal];
        for (int i = 0; i < sharedTotal; i++) {
            groupLengths[i] = leastGroupLength + shares.read(groupLengthBits);
        }
        shares.align();
        boolean[] signed = new boolean[sharedTotal];
        for (int i = 0; i < sharedTotal; i++) {
            signed[i] = shares.read(1) == 1;
        }
        shares.align();
        for (int i = 0; i < sharedTotal; i++) {
            if (signed[i]) {
                shares.skip(128); // an MD5 of the group, unused
            }
        }
        shares.align();
        int[] groupObjects = new int[sharedTotal];
        for (int i = 0; i < sharedTotal; i++) {
            groupObjects[i] = toInt(1 + shares.read(groupObjectsBits));
        }

        // where things are: pages one after another from the first page's object, the shared section's groups
        // one after another from its first object; the first page's shared groups lie inside its own section
        long[] pageStarts = new long[pages];
        long at = firstPageLocation;
        for (int i = 0; i < pages; i++) {
            pageStarts[i] = adjust(at, hintOffset, hintLength);
            at += lengths[i];
        }
        shiftPagesToCrossReference(pageStarts, objectCounts, objectOffset);
        // the shared section's groups: each starts at its first object, numbered on from the section's first
        // object, so it's placed where the cross-reference has that object. The table's own offsets are wrong
        // in about 1 file in 10 that has a section (off by the hint stream's length, or by more), so they're
        // used only for a group whose object the cross-reference doesn't place, moved by however far the last
        // placed group was out.
        long[] groupStarts = new long[sharedTotal];
        int[] groupFirstObjects = new int[sharedTotal];
        Arrays.fill(groupStarts, 0, sharedFirstPage, -1);
        at = firstSharedLocation;
        long correction = 0;
        long number = firstSharedObject;
        for (int i = sharedFirstPage; i < sharedTotal; i++) {
            groupFirstObjects[i] = number <= Integer.MAX_VALUE ? (int) number : -1;
            long table = adjust(at, hintOffset, hintLength);
            long found = objectOffset != null && groupFirstObjects[i] >= 0
                    ? objectOffset.applyAsLong(groupFirstObjects[i]) : -1;
            if (found > 0) {
                correction = found - table;
            }
            groupStarts[i] = found > 0 ? found : table + correction;
            at += groupLengths[i];
            number += groupObjects[i];
        }
        // a group of the first page's is numbered with that page's objects, not the section's
        Arrays.fill(groupFirstObjects, 0, sharedFirstPage, -1);

        int[] pageFirstObjects = new int[pages];
        long first = 1;
        for (int i = 1; i < pages; i++) {
            pageFirstObjects[i] = first <= Integer.MAX_VALUE ? (int) first : -1;
            first += objectCounts[i];
        }
        HintTables tables = new HintTables(pageStarts, lengths, objectCounts, shared, contentOffsets,
                contentLengths, firstSharedObject, sharedFirstPage, groupStarts, groupLengths, groupObjects,
                groupFirstObjects, pageFirstObjects);
        return tables.holdsTogether(fileLength) ? tables : null;
    }

    /**
     * Some writers (Acrobat 4 to 6 among them) put more than the first page in its section, the outlines say,
     * and leave it out of the first page's length, so the table has every later page that far too early. The
     * pages after the first are numbered from 1 in order (Annex F.3), so the cross-reference says where each
     * starts; when every page it places is out by the same amount, they're all moved by it. When they disagree,
     * the numbering isn't the usual one and the table is left as it is. Measured on the QA corpus: moves the
     * pages of 28 files onto their objects, and no others.
     */
    private static void shiftPagesToCrossReference(long[] pageStarts, int[] objectCounts,
                                                   IntToLongFunction objectOffset) {
        if (objectOffset == null || pageStarts.length < 2) {
            return;
        }
        long shift = 0;
        boolean placed = false;
        long number = 1;
        for (int i = 1; i < pageStarts.length && number <= Integer.MAX_VALUE; i++) {
            long found = objectOffset.applyAsLong((int) number);
            if (found > 0) {
                long out = found - pageStarts[i];
                if (placed && out != shift) {
                    return;
                }
                shift = out;
                placed = true;
            }
            number += objectCounts[i];
        }
        if (placed && shift != 0) {
            for (int i = 1; i < pageStarts.length; i++) {
                pageStarts[i] += shift;
            }
        }
    }

    /**
     * Pages inside the file, in order and not overlapping, using shared identifiers that exist; shared groups
     * that can't be where the table puts them are dropped ({@link #getGroupStart} -1).
     */
    private boolean holdsTogether(long fileLength) {
        long previousEnd = 0;
        for (int i = 0; i < pageStarts.length; i++) {
            long end = pageStarts[i] + pageLengths[i];
            if (pageStarts[i] < previousEnd || pageLengths[i] <= 0 || end > fileLength) {
                return false;
            }
            previousEnd = end;
            for (int group : pageSharedGroups[i]) {
                if (group < 0 || group >= groupLengths.length) {
                    return false;
                }
            }
        }
        // a shared group that runs past the end is wrong: it's dropped, and the pages and other groups kept
        for (int i = sharedFirstPage; i < groupStarts.length; i++) {
            if (groupStarts[i] < 0 || groupLengths[i] <= 0 || groupStarts[i] + groupLengths[i] > fileLength) {
                groupStarts[i] = -1;
            }
        }
        return true;
    }

    /**
     * @return where an offset written in the tables really is: past the primary hint stream, the stream's length
     * further on
     */
    static long adjust(long offset, long hintOffset, long hintLength) {
        return offset >= hintOffset ? offset + hintLength : offset;
    }

    public int getPageCount() {
        return pageStarts.length;
    }

    /** @return where page {@code page}'s objects start */
    public long getPageStart(int page) {
        return pageStarts[page];
    }

    /** @return the length of page {@code page}'s objects, from its start */
    public long getPageLength(int page) {
        return pageLengths[page];
    }

    public int getPageObjectCount(int page) {
        return pageObjectCounts[page];
    }

    /** @return the shared object groups page {@code page} uses, by index into the shared object table */
    public int[] getPageSharedGroups(int page) {
        return pageSharedGroups[page].clone();
    }

    /** @return the offset of page {@code page}'s content streams from its start */
    public long getContentOffset(int page) {
        return contentOffsets[page];
    }

    public long getContentLength(int page) {
        return contentLengths[page];
    }

    /** @return the object number of the first object in the shared objects section */
    public int getFirstSharedObject() {
        return firstSharedObject;
    }

    /** @return how many shared groups lie in the first page's section, the first ones of the table */
    public int getSharedFirstPage() {
        return sharedFirstPage;
    }

    public int getSharedGroupCount() {
        return groupLengths.length;
    }

    /**
     * @return where shared group {@code group} starts; -1 for one in the first page's section
     * ({@link #getSharedFirstPage}), which comes with that section, or for one the table got wrong
     */
    public long getGroupStart(int group) {
        return groupStarts[group];
    }

    public long getGroupLength(int group) {
        return groupLengths[group];
    }

    public int getGroupObjectCount(int group) {
        return groupObjectCounts[group];
    }

    /**
     * @return the object number of page {@code page}'s first object: for the first page, its page object
     * ({@code /O}), which needn't be the first in its section; for the rest, numbered from 1 in page order
     * (Annex F.3)
     */
    public int getPageFirstObject(int page) {
        return pageFirstObjects[page];
    }

    /** @return the object number of shared group {@code group}'s first object, or -1 for a first page's group */
    public int getGroupFirstObject(int group) {
        return groupFirstObjects[group];
    }

    /**
     * @return true when the cross-reference places page {@code page}'s first object where the tables start the
     * page, or doesn't place it (it's in an object stream, or no lookup was given): its section is where the tables
     * say, as far as can be told. False for a page the tables have wrong, whose section is then not to be trusted;
     * its shared groups are placed by the cross-reference regardless.
     */
    public boolean isPageWhereHinted(int page) {
        return pagesWhereHinted[page];
    }

    private boolean[] placePages(IntToLongFunction objectOffset) {
        boolean[] placed = new boolean[pageStarts.length];
        for (int i = 0; i < placed.length; i++) {
            int first = pageFirstObjects[i];
            if (first <= 0) {
                continue;
            }
            long offset = objectOffset != null ? objectOffset.applyAsLong(first) : -1;
            // the first page's object needn't open its section, the others' do
            placed[i] = offset < 0 || (i == 0 ? offset >= pageStarts[i] && offset < pageStarts[i] + pageLengths[i]
                    : offset == pageStarts[i]);
        }
        return placed;
    }

    private static int toInt(long value) {
        if (value > Integer.MAX_VALUE) {
            throw new IllegalStateException("count out of range: " + value);
        }
        return (int) value;
    }

    /** Reads big-endian bit fields, most significant bit first. */
    private static final class Bits {
        private final byte[] bytes;
        private long bit;

        Bits(byte[] bytes, int byteOffset) {
            this.bytes = bytes;
            this.bit = (long) byteOffset * 8;
        }

        long read(int count) {
            if (count < 0 || count > 32) {
                throw new IllegalStateException("field of " + count + " bits");
            }
            long value = 0;
            for (int i = 0; i < count; i++) {
                int b = bytes[(int) (bit >>> 3)] & 0xff;
                value = (value << 1) | ((b >>> (7 - (bit & 7))) & 1);
                bit++;
            }
            return value;
        }

        /** A 16-bit header field giving a number of bits: at most 32. */
        int width() {
            return (int) read(16);
        }

        void skip(int count) {
            bit += count;
            if (bit > (long) bytes.length * 8) {
                throw new IndexOutOfBoundsException("past the end of the hint stream");
            }
        }

        void align() {
            bit = (bit + 7) & ~7L;
        }
    }
}
