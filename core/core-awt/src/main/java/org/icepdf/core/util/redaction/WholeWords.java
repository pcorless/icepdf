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
package org.icepdf.core.util.redaction;

import java.util.regex.Pattern;

/**
 * Where a whole-word term counts: no letter, digit or combining mark right before or after it, read
 * as Unicode, so "Klein" is not a word of "Kleinwaldau" and "José" ends at the "é". An edge of the
 * term that is itself punctuation has no boundary to respect ("Dr." is found before any letter).
 * The masker and the verifier share this, so what is masked is what verification looks for.
 */
final class WholeWords {

    private static final String WORD_CHAR = "[\\p{L}\\p{M}\\p{N}]";

    private WholeWords() {
    }

    /** True when {@code [start, end)} of {@code text} is a whole word as {@link #pattern} reads one. */
    static boolean isWholeWord(CharSequence text, int start, int end) {
        if (start >= end) {
            return false;
        }
        if (isWordChar(Character.codePointAt(text, start)) && start > 0
                && isWordChar(Character.codePointBefore(text, start))) {
            return false;
        }
        return !(isWordChar(Character.codePointBefore(text, end)) && end < text.length()
                && isWordChar(Character.codePointAt(text, end)));
    }

    /** The quoted term, with a boundary at each edge where the term starts or ends with a word character. */
    static String pattern(String term) {
        String quoted = Pattern.quote(term);
        String prefix = isWordChar(term.codePointAt(0)) ? "(?<!" + WORD_CHAR + ")" : "";
        String suffix = isWordChar(term.codePointBefore(term.length())) ? "(?!" + WORD_CHAR + ")" : "";
        return prefix + quoted + suffix;
    }

    private static boolean isWordChar(int codePoint) {
        if (Character.isLetterOrDigit(codePoint)) {
            return true;
        }
        int type = Character.getType(codePoint);
        return type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK || type == Character.LETTER_NUMBER
                || type == Character.OTHER_NUMBER;
    }
}
