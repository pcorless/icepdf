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

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 *
 */
public class ByteBufferUtil {

    public static ByteBuffer sliceObjectStream(ByteBuffer objectByteBuffer, int objectOffsetStart, int objectOffsetEnd) {
        int streamLength = objectOffsetEnd - objectOffsetStart;
        int oldLimit = objectByteBuffer.limit();
        int boundLimit = Math.min(objectOffsetStart + streamLength, objectByteBuffer.capacity());

        objectByteBuffer.position(objectOffsetStart);
        objectByteBuffer.limit(boundLimit);
        ByteBuffer streamByteBuffer = objectByteBuffer.slice();
        objectByteBuffer.limit(oldLimit);
        return streamByteBuffer;
    }

    public static int findReverseString(ByteBuffer byteBuffer, int limit, final byte[] stingBytes) {
        return findReverseString(byteBuffer, limit, 0, stingBytes);
    }

    /**
     * Reads the token that ends just before the buffer's position, scanning back to the previous white space,
     * and parses it as an integer.  The position is left on that white space, or at 0 when the token starts
     * the buffer.
     *
     * @throws NumberFormatException if the token is not an integer.
     */
    public static int findReverseNexNumber(ByteBuffer byteBuffer) {
        int end = byteBuffer.position();
        // -1: no white space before the token, so it starts at offset 0
        int start = -1;
        for (int i = end - 1; i >= 0; i--) {
            if (byteBuffer.get(i) <= 32) {
                start = i;
                break;
            }
        }
        byteBuffer.position(start + 1);
        byte[] number = new byte[end - start - 1];
        byteBuffer.get(number);
        byteBuffer.position(Math.max(start, 0)); // skip white space.
        return Integer.parseInt(new String(number, StandardCharsets.ISO_8859_1));
    }

    /**
     * Finds the last occurrence of {@code stingBytes} lying wholly in {@code [end, start)}, scanning back from
     * {@code start}.
     *
     * @return where it starts, with the buffer's position left there; {@code start}, with the position there,
     * when there's none
     */
    public static int findReverseString(ByteBuffer byteBuffer, int start, int end, final byte[] stingBytes) {
        int at = lastIndexOf(byteBuffer, Math.max(0, end), start, stingBytes);
        byteBuffer.position(at >= 0 ? at : start);
        return byteBuffer.position();
    }

    /**
     * Finds {@code stingBytes} from the buffer's position on.
     *
     * @return true when found, with the position left just past it; false, with the position at the limit,
     * when it isn't there whole
     */
    public static boolean findString(ByteBuffer byteBuffer, final byte[] stingBytes) {
        int at = indexOf(byteBuffer, byteBuffer.position(), byteBuffer.limit(), stingBytes);
        if (at < 0) {
            byteBuffer.position(byteBuffer.limit());
            return false;
        }
        byteBuffer.position(at + stingBytes.length);
        return true;
    }

    /**
     * @return where the first occurrence of {@code pattern} lying wholly in {@code [from, to)} starts, or -1;
     * reads with absolute gets, leaving the buffer's position alone
     */
    public static int indexOf(ByteBuffer byteBuffer, int from, int to, byte[] pattern) {
        int n = pattern.length;
        if (n == 0) {
            return from <= to ? from : -1;
        }
        byte first = pattern[0];
        outer:
        for (int i = Math.max(0, from), last = to - n; i <= last; i++) {
            if (byteBuffer.get(i) != first) {
                continue;
            }
            for (int j = 1; j < n; j++) {
                if (byteBuffer.get(i + j) != pattern[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /**
     * @return where the last occurrence of {@code pattern} lying wholly in {@code [from, to)} starts, or -1;
     * reads with absolute gets, leaving the buffer's position alone
     */
    public static int lastIndexOf(ByteBuffer byteBuffer, int from, int to, byte[] pattern) {
        int n = pattern.length;
        if (n == 0) {
            return from <= to ? to : -1;
        }
        byte first = pattern[0];
        outer:
        for (int i = to - n, start = Math.max(0, from); i >= start; i--) {
            if (byteBuffer.get(i) != first) {
                continue;
            }
            for (int j = 1; j < n; j++) {
                if (byteBuffer.get(i + j) != pattern[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /**
     * @return true for a PDF white-space character (§7.2.3) or delimiter (§7.2.4): what may come either side of
     * a keyword
     */
    public static boolean isDelimiter(byte b) {
        switch (b) {
            case 0: case 9: case 10: case 12: case 13: case 32:
            case '(': case ')': case '<': case '>': case '[': case ']': case '{': case '}': case '/': case '%':
                return true;
            default:
                return false;
        }
    }

    /**
     * @return true when the {@code length} bytes at {@code at} stand alone as a token: the buffer's start or a
     * delimiter before them, its limit or a delimiter after them. So {@code xref} at the end of {@code startxref}
     * isn't one.
     */
    public static boolean isTokenAt(ByteBuffer byteBuffer, int at, int length) {
        return (at == 0 || isDelimiter(byteBuffer.get(at - 1)))
                && (at + length >= byteBuffer.limit() || isDelimiter(byteBuffer.get(at + length)));
    }

    /**
     * As {@link #findString}, for {@code keyword} standing alone as a token ({@link #isTokenAt}).
     */
    public static boolean findToken(ByteBuffer byteBuffer, byte[] keyword) {
        int from = byteBuffer.position();
        int limit = byteBuffer.limit();
        int at;
        while ((at = indexOf(byteBuffer, from, limit, keyword)) >= 0) {
            if (isTokenAt(byteBuffer, at, keyword.length)) {
                byteBuffer.position(at + keyword.length);
                return true;
            }
            from = at + 1;
        }
        byteBuffer.position(limit);
        return false;
    }

    /**
     * As {@link #lastIndexOf}, for {@code keyword} standing alone as a token ({@link #isTokenAt}).
     */
    public static int lastIndexOfToken(ByteBuffer byteBuffer, int from, int to, byte[] keyword) {
        int at;
        while ((at = lastIndexOf(byteBuffer, from, to, keyword)) >= 0) {
            if (isTokenAt(byteBuffer, at, keyword.length)) {
                return at;
            }
            to = at + keyword.length - 1;
        }
        return -1;
    }

    public static String stringFromBuffer(ByteBuffer buf, Charset charset) {
        CharBuffer cb = charset.decode(buf.duplicate());
        return (cb.toString());
    }
    public static String stringFromBuffer(ByteBuffer buf) {
        Charset charset = StandardCharsets.UTF_8;
        return (stringFromBuffer(buf, charset));
    }
}

