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

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The linearization parameter dictionary at the start of a linearized file (ISO 32000-1 Annex F.2.2), as far as
 * fetching ranges needs it: the file's length when it was linearized ({@code /L}) and where the first page's
 * section ends ({@code /E}). GH-707.
 * <p>
 * Read from the first bytes only, before the file is parsed: it must be the first object, within the first
 * kilobyte. A file changed after it was linearized (an incremental update) has another length, and its hints are
 * no longer to be trusted, so {@link #isCurrent} checks {@code /L} against the length the server gave.
 */
public final class LinearizationParameters {

    /** The dictionary must start this close to the start of the file. */
    public static final int SEARCH = 1024;

    private static final Pattern FIRST_OBJECT = Pattern.compile(
            "\\A%PDF-\\d\\.\\d[^\\n\\r]*[\\r\\n]+(?:%[^\\n\\r]*[\\r\\n]+)*\\s*\\d+\\s+\\d+\\s+obj\\s*<<(.*?)>>",
            Pattern.DOTALL);
    private static final Pattern LINEARIZED = Pattern.compile("/Linearized\\s+[\\d.]+");
    private static final Pattern LENGTH = Pattern.compile("/L\\s+(\\d{1,18})(?![\\d.])");
    private static final Pattern FIRST_PAGE_END = Pattern.compile("/E\\s+(\\d{1,18})(?![\\d.])");
    private static final Pattern PAGE_COUNT = Pattern.compile("/N\\s+(\\d{1,9})(?![\\d.])");
    private static final Pattern FIRST_PAGE_OBJECT = Pattern.compile("/O\\s+(\\d{1,9})(?![\\d.])");
    private static final Pattern HINTS = Pattern.compile("/H\\s*\\[\\s*(\\d{1,18})\\s+(\\d{1,18})"
            + "(?:\\s+(\\d{1,18})\\s+(\\d{1,18}))?\\s*]");

    private final long length;
    private final long firstPageEnd;
    private final int pageCount;
    private final int firstPageObject;
    private final long[] hints;

    private LinearizationParameters(long length, long firstPageEnd, int pageCount, int firstPageObject,
                                    long[] hints) {
        this.length = length;
        this.firstPageEnd = firstPageEnd;
        this.pageCount = pageCount;
        this.firstPageObject = firstPageObject;
        this.hints = hints;
    }

    /**
     * @param head the first bytes of the file
     * @return the parameters, or null for a file that isn't linearized or whose dictionary can't be read
     */
    public static LinearizationParameters read(byte[] head) {
        if (head == null) {
            return null;
        }
        String text = new String(head, 0, Math.min(head.length, SEARCH), StandardCharsets.ISO_8859_1);
        Matcher first = FIRST_OBJECT.matcher(text);
        if (!first.find()) {
            return null;
        }
        String dictionary = first.group(1);
        if (!LINEARIZED.matcher(dictionary).find()) {
            return null;
        }
        Matcher length = LENGTH.matcher(dictionary);
        Matcher end = FIRST_PAGE_END.matcher(dictionary);
        if (!length.find() || !end.find()) {
            return null;
        }
        Matcher pages = PAGE_COUNT.matcher(dictionary);
        Matcher firstPage = FIRST_PAGE_OBJECT.matcher(dictionary);
        Matcher hints = HINTS.matcher(dictionary);
        long[] hintStreams = null;
        if (hints.find()) {
            hintStreams = hints.group(3) != null
                    ? new long[]{Long.parseLong(hints.group(1)), Long.parseLong(hints.group(2)),
                    Long.parseLong(hints.group(3)), Long.parseLong(hints.group(4))}
                    : new long[]{Long.parseLong(hints.group(1)), Long.parseLong(hints.group(2))};
        }
        return new LinearizationParameters(Long.parseLong(length.group(1)), Long.parseLong(end.group(1)),
                pages.find() ? Integer.parseInt(pages.group(1)) : -1,
                firstPage.find() ? Integer.parseInt(firstPage.group(1)) : -1, hintStreams);
    }

    /** @return the file's length when it was linearized, {@code /L} */
    public long getLength() {
        return length;
    }

    /** @return the offset just past the first page's section, {@code /E} */
    public long getFirstPageEnd() {
        return firstPageEnd;
    }

    /** @return the number of pages, {@code /N}, or -1 when it's missing */
    public int getPageCount() {
        return pageCount;
    }

    /** @return the object number of the first page's page object, {@code /O}, or -1 when it's missing */
    public int getFirstPageObject() {
        return firstPageObject;
    }

    /**
     * @return {@code /H}: the primary hint stream's offset and length, then the overflow hint stream's when there
     * is one; or null when it's missing
     */
    public long[] getHints() {
        return hints != null ? hints.clone() : null;
    }

    /**
     * @param fileLength the file's length now
     * @return true when the file hasn't changed since it was linearized and {@code /E} lies inside it
     */
    public boolean isCurrent(long fileLength) {
        return length == fileLength && firstPageEnd > 0 && firstPageEnd <= fileLength;
    }
}
