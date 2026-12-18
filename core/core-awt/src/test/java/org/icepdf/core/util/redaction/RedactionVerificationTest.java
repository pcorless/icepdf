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

import org.icepdf.core.pobjects.Document;
import org.icepdf.core.pobjects.Page;
import org.icepdf.core.search.SearchTerm;
import org.icepdf.core.util.updater.WriteMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.*;
import java.io.ByteArrayOutputStream;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The verification pass: what it can establish about a redacted document, and what it refuses to
 * claim.
 */
public class RedactionVerificationTest {

    @DisplayName("a clean redaction verifies")
    @Test
    public void cleanRedactionVerifies() throws Exception {
        RedactionReport report = redact("simple_tj.pdf", "bravo", RedactionOptions.defaults());

        assertEquals(RedactionConfidence.VERIFIED, report.getConfidence(),
                "nothing found, nothing unverifiable, nothing degraded: " + report.getUnverifiableRegions());
        assertEquals(1f, report.getScore(), 0.001f);
        assertEquals(0, report.getRawByteMatchesAfter(), "no trace should remain in the bytes");
        assertTrue(report.getHitsAfterByTerm().values().stream().allMatch(hits -> hits == 0),
                "nothing should still be findable: " + report.getHitsAfterByTerm());
    }

    @DisplayName("the before count says what was there to start with")
    @Test
    public void beforeCountsWhatWasThere() throws Exception {
        Document document = open("positionless_text.pdf");
        RedactionReport report;
        try {
            annotate(document, "bravo");
            Redactor.configure(document, RedactionRequest.ofAnnotationsAndTerms(terms("bravo")));
            save(document);
            report = document.getRedactionReport();
        } finally {
            document.dispose();
        }

        assertTrue(report.getHitsBeforeByTerm().get("bravo") > 0,
                "the term was in the document before: " + report.getHitsBeforeByTerm());
        assertEquals(0, (int) report.getHitsAfterByTerm().get("bravo"), "and not after");
        assertEquals(RedactionConfidence.VERIFIED, report.getConfidence());
    }

    /**
     * The pass asks whether the term is still in the document, not whether the configured subset of
     * targets was processed. Narrowing the scope and leaving the word on a page is therefore a
     * failure, and deliberately so: the question a reader of this report is asking is "is it safe to
     * release this", and "the parts you asked for went" is not an answer to it.
     */
    @DisplayName("scope is not an excuse: a term left on a page still fails")
    @Test
    public void narrowedScopeStillFailsIfTheTermSurvives() throws Exception {
        RedactionReport report = redactTerms("positionless_text.pdf", "bravo",
                RedactionOptions.defaults());

        assertEquals(RedactionConfidence.FAILED, report.getConfidence(),
                "a term-only request never touches page content, so the word is still on the page");
        assertTrue(report.getHitsAfterByTerm().get("bravo") > 0,
                "and the report should say it is still findable");
    }

    /**
     * The check that gives the rest of the report its weight. An image burn is deliberately left in
     * scope while the text is not, so the word survives on the page: the pass must call that a
     * failure rather than reporting the counts it collected and moving on.
     */
    @DisplayName("a surviving word is a failure, whatever else the report says")
    @Test
    public void survivingTextFails() throws Exception {
        Document document = open("simple_tj.pdf");
        RedactionReport report;
        try {
            annotate(document, "bravo");
            // Images only: the annotation covers text, which is now out of scope, so nothing is
            // removed and "bravo" is still on the page afterwards.
            Redactor.configure(document, RedactionRequest.ofAnnotationsAndTerms(terms("bravo"))
                    .with(RedactionOptions.defaults().targets(EnumSet.of(RedactionTarget.IMAGES))));
            save(document);
            report = document.getRedactionReport();
        } finally {
            document.dispose();
        }

        assertEquals(RedactionConfidence.FAILED, report.getConfidence(),
                "the term is still in the document, so this cannot be anything but a failure");
        assertEquals(0f, report.getScore(), 0.001f, "a failure scores zero");
        assertTrue(report.getHitsAfterByTerm().get("bravo") > 0,
                "and the report should say where it was found");
    }

    /**
     * Extraction and byte scanning catch different things, so the failure has to be reachable from
     * either. Here the text is gone from the page but its bytes are still in the file.
     */
    @DisplayName("a word that is unreadable but still in the bytes is a failure")
    @Test
    public void bytesAloneCanFail() throws Exception {
        RedactionReport report = redactTerms("positionless_text.pdf", "bravo",
                RedactionOptions.defaults().targets(EnumSet.of(RedactionTarget.OUTLINE)));

        // Only the bookmark was in scope, so the comment and the metadata still carry the word -
        // in the file, whether or not any page shows it.
        assertEquals(RedactionConfidence.FAILED, report.getConfidence(),
                "the word is still in the file: " + report);
        assertTrue(report.getRawByteMatchesAfter() > 0,
                "and it was the byte scan that found it");
    }

    @DisplayName("an image burn cannot be verified, and the report says so rather than claiming it is clean")
    @Test
    public void imageBurnIsUnverifiable() throws Exception {
        Document document = open("rotated_image.pdf");
        RedactionReport report;
        try {
            document.getPageTree().getPage(0).init();
            document.getPageTree().getPage(0).addAnnotation(
                    RedactionFixtures.redactionOver(document, new Rectangle(142, 102, 26, 26)));
            save(document);
            report = document.getRedactionReport();
        } finally {
            document.dispose();
        }

        assertEquals(1, report.getImagesBurned(), "an image should have been burned");
        assertEquals(RedactionConfidence.UNVERIFIED, report.getConfidence(),
                "pixels can be confirmed changed, but not that the right pixels changed");
        assertTrue(report.getUnverifiableRegions().stream()
                        .anyMatch(region -> region.getReason() == UnverifiableRegion.Reason.RASTER_CONTENT),
                "and the reason should be recorded: " + report.getUnverifiableRegions());
        assertTrue(report.getScore() < 1f, "an unverified result should not score as a clean one");
    }

    @DisplayName("terms can be hashed so the report is safe to keep")
    @Test
    public void termsCanBeHashed() throws Exception {
        RedactionReport report = redactTerms("positionless_text.pdf", "bravo",
                RedactionOptions.defaults().hashTermsInReport(true));

        assertFalse(report.getHitsBeforeByTerm().containsKey("bravo"),
                "the plaintext term should not be in the report: " + report.getHitsBeforeByTerm());
        assertEquals(1, report.getHitsBeforeByTerm().size(), "but the count should still be there");
        assertFalse(report.toJson().contains("bravo"),
                "and it should not appear in the serialised form either");
    }

    @DisplayName("verification can be switched off")
    @Test
    public void verificationCanBeSwitchedOff() throws Exception {
        RedactionReport report = redact("simple_tj.pdf", "bravo",
                RedactionOptions.defaults().verify(false));

        assertNull(report.getConfidence(), "nothing was verified, so nothing should be claimed");
        assertTrue(report.getHitsAfterByTerm().isEmpty());
    }

    @DisplayName("the serialised report carries the verification")
    @Test
    public void jsonCarriesVerification() throws Exception {
        String json = redact("simple_tj.pdf", "bravo", RedactionOptions.defaults()).toJson();

        assertTrue(json.contains("\"confidence\": \"VERIFIED\""), json);
        assertTrue(json.contains("\"score\": 1.0"), json);
        assertTrue(json.contains("\"rawByteMatchesAfter\": 0"), json);
    }

    // -- helpers ---------------------------------------------------------------------------------

    /**
     * GH-636: a full save packs dictionaries into object streams, compressed, where a scan of the
     * file's bytes can't see the strings in them. The comment left in by an out-of-scope target is
     * such a string, so the verifier has to look inside the object streams to find it.
     */
    @DisplayName("a word left in an object stream is a failure")
    @Test
    public void wordInObjectStreamFails() throws Exception {
        Document document = open("positionless_text.pdf");
        RedactionReport report;
        byte[] written;
        try {
            annotate(document, "bravo");
            Redactor.configure(document, RedactionRequest.ofAnnotationsAndTerms(terms("bravo"))
                    .with(RedactionOptions.defaults().targets(EnumSet.of(RedactionTarget.PAGE_CONTENT,
                            RedactionTarget.OUTLINE, RedactionTarget.METADATA))));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.saveToOutputStream(out, WriteMode.FULL_UPDATE);
            written = out.toByteArray();
            report = document.getRedactionReport();
        } finally {
            document.dispose();
        }

        // the premise: the comment is all that is left, and its string is packed, so the word is
        // nowhere in the file's own bytes.
        String bytes = new String(written, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(bytes.contains("/ObjStm"), "the save should pack objects into object streams");
        assertEquals(0, RedactionVerifier.countInSyntax(bytes, "bravo"), "the word should be out of sight");

        assertEquals(RedactionConfidence.FAILED, report.getConfidence(),
                "the comment still carries the word: " + report);
        assertTrue(report.getRawByteMatchesAfter() > 0, report.toJson());
    }

    /**
     * An object stream starts with an index: pairs of object numbers and offsets. A numeric term (an
     * account's last digits, "8049") equal to one of those offsets isn't in the document, but it was
     * counted as a leak, so verification failed or passed depending on how big the objects were.
     */
    @DisplayName("a number term equal to an offset in an object stream's index is not a leak")
    @Test
    public void numberInObjectStreamIndexIsNotALeak() throws Exception {
        Document document = open("positionless_text.pdf");
        byte[] written;
        try {
            annotate(document, "bravo");
            Redactor.configure(document, RedactionRequest.ofAnnotationsAndTerms(terms("bravo")));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.saveToOutputStream(out, WriteMode.FULL_UPDATE);
            written = out.toByteArray();
        } finally {
            document.dispose();
        }

        // an offset from an index that appears nowhere else in the file as a number of its own
        String raw = new String(written, java.nio.charset.StandardCharsets.ISO_8859_1);
        java.util.regex.Matcher dict = java.util.regex.Pattern
                .compile("<<(/Type /ObjStm[^>]*)>>\\s*stream\\r?\\n").matcher(raw);
        List<String> offsets = new ArrayList<>();
        StringBuilder everythingElse = new StringBuilder(raw);
        while (dict.find()) {
            int first = Integer.parseInt(entry(dict.group(1), "First"));
            int length = Integer.parseInt(entry(dict.group(1), "Length"));
            String decoded = inflate(written, dict.end(), length);
            String[] index = decoded.substring(0, first).trim().split("\\s+");
            for (int i = 1; i < index.length; i += 2) {
                offsets.add(index[i]);
            }
            everythingElse.append('\n').append(decoded.substring(first));
        }
        String term = offsets.stream().filter(o -> o.length() >= 3)
                .filter(o -> RedactionVerifier.countInSyntax(everythingElse.toString(), o) == 0)
                .findFirst().orElse(null);
        assertNotNull(term, "the fixture should have an index offset found nowhere else: " + offsets);

        java.nio.file.Path file = java.nio.file.Files.createTempFile("objstm-index", ".pdf");
        Document original = open("positionless_text.pdf");
        try {
            java.nio.file.Files.write(file, written);
            RedactionReport report = new RedactionReport();
            RedactionVerifier.verify(file, original, RedactionRequest.ofTerms(terms(term)), report);
            assertEquals(0, report.getRawByteMatchesAfter(), "offset " + term + " counted: " + report.toJson());
            assertNotEquals(RedactionConfidence.FAILED, report.getConfidence(), report.toJson());
        } finally {
            original.dispose();
            java.nio.file.Files.deleteIfExists(file);
        }
    }

    private static String entry(String dictionary, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("/" + key + " (\\d+)").matcher(dictionary);
        assertTrue(m.find(), key + " in " + dictionary);
        return m.group(1);
    }

    private static String inflate(byte[] data, int offset, int length) throws Exception {
        java.util.zip.Inflater inflater = new java.util.zip.Inflater();
        try {
            inflater.setInput(data, offset, length);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            while (!inflater.finished()) {
                int count = inflater.inflate(buffer);
                if (count == 0 && inflater.needsInput()) break;
                out.write(buffer, 0, count);
            }
            return out.toString(java.nio.charset.StandardCharsets.ISO_8859_1);
        } finally {
            inflater.end();
        }
    }

    private Document open(String fixture) throws Exception {
        Document document = new Document();
        document.setFile(Paths.get("src/test/resources/redaction/" + fixture).toString());
        return document;
    }

    /**
     * Redacts a word by annotation, so the verification has only what the burn recorded to go on.
     */
    private RedactionReport redact(String fixture, String word, RedactionOptions options) throws Exception {
        Document document = open(fixture);
        try {
            annotate(document, word);
            Redactor.configure(document, RedactionRequest.ofAnnotations().with(options));
            save(document);
            return document.getRedactionReport();
        } finally {
            document.dispose();
        }
    }

    /**
     * Redacts by term, with no annotation at all.
     */
    private RedactionReport redactTerms(String fixture, String word, RedactionOptions options) throws Exception {
        Document document = open(fixture);
        try {
            Redactor.configure(document, RedactionRequest.ofTerms(terms(word)).with(options));
            save(document);
            return document.getRedactionReport();
        } finally {
            document.dispose();
        }
    }

    private void annotate(Document document, String word) throws Exception {
        Page page = document.getPageTree().getPage(0);
        page.init();
        List<Rectangle> bounds = RedactionFixtures.wordBounds(page, Collections.singletonList(word));
        assertFalse(bounds.isEmpty(), "fixture should contain '" + word + "'");
        page.addAnnotation(RedactionFixtures.redactionOver(document, bounds.get(0)));
    }

    private void save(Document document) throws Exception {
        document.saveToOutputStream(new ByteArrayOutputStream(), WriteMode.FULL_UPDATE);
    }

    private List<SearchTerm> terms(String word) {
        return Collections.singletonList(new SearchTerm(word, false, false, false));
    }

    /**
     * Redacting a number (a year, an amount) must not fail because the same digits occur inside the
     * coordinates of a drawing or a cross-reference offset: those are other numbers, not the term.
     * 2005CAT.pdf with "1949" reported 66 leaks, every one inside a path coordinate.
     */
    @DisplayName("a number term inside a longer number token is not a leak; as a token or in a string it is")
    @Test
    public void numberTokensAreNotLeaks() {
        assertEquals(0, RedactionVerifier.countInSyntax("787.05896 444.19495 l 858.19495 440.06 l", "1949"),
                "coordinates that contain the digits");
        assertEquals(0, RedactionVerifier.countInSyntax("0000194912 00000 n\n", "1949"), "an xref offset");
        assertEquals(0, RedactionVerifier.countInSyntax("[-19490.5 2]", "1949"), "a signed number in an array");
        assertEquals(1, RedactionVerifier.countInSyntax("BT (Since 1949) Tj ET", "1949"), "the term in a string");
        assertEquals(1, RedactionVerifier.countInSyntax("BT (19495) Tj ET", "1949"),
                "digits in a string count, even inside a longer number");
        assertEquals(1, RedactionVerifier.countInSyntax("12 1949 Td", "1949"), "the term as a whole token");
        assertEquals(2, RedactionVerifier.countInSyntax("(bravo) 12.5 (bravo)", "bravo"), "words are unaffected");
    }

    /**
     * GH-717: a short term inside a PDF name is PDF syntax, not document text. Chrome writes
     * {@code /Lang} and {@code /PageMode /UseOutlines} into every file, so "Lan" and "ines" failed
     * every redaction though nothing was left.
     */
    @DisplayName("a term inside a longer word of a name token is not a leak; a whole word of a name is")
    @Test
    public void nameTokensAreNotLeaks() {
        assertEquals(0, RedactionVerifier.countInSyntax("<< /Lang (en-US) >>", "Lan"), "the catalog's /Lang");
        assertEquals(0, RedactionVerifier.countInSyntax("/PageMode /UseOutlines", "ines"), "a page mode");
        assertEquals(0, RedactionVerifier.countInSyntax("/BaseFont /ABCDEF+Arial", "BCD"), "a subset tag");
        assertEquals(0, RedactionVerifier.countInSyntax("/Type/Catalog/Lang(en)", "Lan"), "no white space");
        assertEquals(1, RedactionVerifier.countInSyntax("/AS /Lan", "Lan"), "the whole name");
        assertEquals(1, RedactionVerifier.countInSyntax("/D /JohnSmith", "John"), "a camel-case word of a name");
        assertEquals(1, RedactionVerifier.countInSyntax("/D /Dest_John_2", "John"), "a delimited word of a name");
        assertEquals(1, RedactionVerifier.countInSyntax("/D /JohnSmith", "JohnSmith"), "a name equal to the term");
        assertEquals(1, RedactionVerifier.countInSyntax("BT (Lang) Tj ET", "Lan"), "a string is not a name");
        assertEquals(1, RedactionVerifier.countInSyntax("/Lang (Lan)", "Lan"), "the term in a string beside one");
    }

    /**
     * GH-735: a whole-word term counts only where it is a whole word, as the search that burns it
     * and the masker read it. "Klein" (a surname) inside "Kleinwaldau" (a town left on the page)
     * failed verification though nothing was left.
     */
    @DisplayName("a whole-word term inside a longer word is not a leak")
    @Test
    public void wholeWordTermsCountOnlyAsWords() {
        assertEquals(0, RedactionVerifier.countIn("Kleinwaldau, Am Markt", "Klein", true), "inside a word");
        assertEquals(1, RedactionVerifier.countIn("Kleinwaldau, Am Markt", "Klein", false), "not whole-word");
        assertEquals(1, RedactionVerifier.countIn("Frau Klein, Kleinwaldau", "Klein", true), "the word itself");
        assertEquals(0, RedactionVerifier.countIn("Jürgens", "Jürgen", true), "a German surname's stem");
        assertEquals(0, RedactionVerifier.countIn("Müllerová", "Müller", true), "a letter outside ASCII after it");
        assertEquals(0, RedactionVerifier.countIn("Rene\u0301e", "Rene", true), "a decomposed accent after it");
        assertEquals(1, RedactionVerifier.countIn("(José)", "José", true), "ending in an accented letter");
        assertEquals(1, RedactionVerifier.countIn("Dr.Klein", "Dr.", true), "punctuation at the edge");
        assertEquals(0, RedactionVerifier.countInSyntax("BT (Kleinwaldau) Tj ET", "Klein", true), "in a string");
        assertEquals(1, RedactionVerifier.countInSyntax("BT (Klein) Tj ET", "Klein", true), "a word in a string");
    }

    @DisplayName("a whole-word term left only inside a longer word verifies")
    @Test
    public void wholeWordTermInsideAWordVerifies() throws Exception {
        Document document = open("simple_tj.pdf");
        RedactionReport report;
        try {
            Redactor.configure(document, RedactionRequest.ofTerms(
                    Collections.singletonList(new SearchTerm("brav", true, true, false))));
            save(document);
            report = document.getRedactionReport();
        } finally {
            document.dispose();
        }

        assertNotEquals(RedactionConfidence.FAILED, report.getConfidence(),
                "\"brav\" is only part of \"bravo\": " + report.toJson());
        assertEquals(0, report.getRawByteMatchesAfter(), report.toJson());
    }

    @DisplayName("the masker reads whole words by Unicode")
    @Test
    public void maskerReadsWholeWordsByUnicode() {
        TermMasker masker = new TermMasker(Collections.singletonList(new SearchTerm("José", true, true, false)), "#");
        assertEquals("by # Díaz", masker.mask("by José Díaz"), "a term ending in an accented letter");
        assertEquals("Joséphine", masker.mask("Joséphine"), "inside a longer word");
        TermMasker klein = new TermMasker(Collections.singletonList(new SearchTerm("Klein", true, true, false)), "#");
        assertEquals("Kleinwaldau, #", klein.mask("Kleinwaldau, Klein"));
    }
}
