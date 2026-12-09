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
package org.icepdf.core.pobjects.graphics.images;

import org.icepdf.core.pobjects.DictionaryEntries;
import org.icepdf.core.pobjects.Name;
import org.icepdf.core.pobjects.Resources;
import org.icepdf.core.pobjects.filters.CCITTFaxDecoder;
import org.icepdf.core.pobjects.graphics.GraphicsState;
import org.icepdf.core.pobjects.graphics.Shapes;
import org.icepdf.core.util.Library;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GH-240: FaxDecoder's retry when a fax's K does not match its data (iText 5.0.3 writes K 0 for Group 4).
 * GH-715: an image whose /Rows is less than its /Height.
 */
public class FaxDecoderTest {

    private static final Path FIXTURES = Path.of("src/test/resources/ccitt");

    @DisplayName("Group 4 data labelled K 0: the Group 4 retry starts from a white buffer")
    @ParameterizedTest(name = "K 0 retry: {0}")
    @ValueSource(strings = {"checker", "stripes", "vertical", "narrow"})
    public void wrongKRetryStartsClean(String picture) throws Exception {
        // These fixtures make the 1D decode throw part way, after it has set some black runs.  The retry used to
        // decode into that buffer, and as decoding only ever sets bits, the stray runs stayed in the image.
        byte[] pbm = Files.readAllBytes(FIXTURES.resolve(picture + ".pbm"));
        String[] header = new String(pbm, 0, Math.min(pbm.length, 40), StandardCharsets.ISO_8859_1).split("\\s+");
        int width = Integer.parseInt(header[1]);
        int height = Integer.parseInt(header[2]);
        int size = height * ((width + 7) >> 3);
        byte[] g4 = Files.readAllBytes(FIXTURES.resolve(picture + ".g4.ccitt"));

        byte[] expected = new byte[size];
        new CCITTFaxDecoder(1, width, height).decodeT6(expected, g4, 0, height);

        byte[] retried = FaxDecoder.ccittFaxDecodeCCITTFaxDecoder(g4, 0, false, width, height, size);
        assertArrayEquals(expected, retried, picture + ": the failed 1D attempt left black runs behind");
    }

    @Test
    @DisplayName("/Rows less than /Height: every row of the data is drawn")
    public void rowsLessThanHeightDecodesEveryRow() throws Exception {
        // AutoCAD's pdfplot writes /Rows equal to /Columns, short of /Height, while the data holds every row.
        // Decoded at /Rows the buffer was too short for the /Height raster, and the image was dropped.
        byte[] g4 = Files.readAllBytes(FIXTURES.resolve("stripes.g4.ccitt"));
        int width = 64;
        int height = 32;
        BufferedImage expected = decodeFax(g4, width, height, height);
        BufferedImage shortRows = decodeFax(g4, width, height, height / 2);

        assertNotNull(shortRows, "the image was dropped");
        assertEquals(height, shortRows.getHeight());
        boolean twoColoursPastRows = false;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                assertEquals(expected.getRGB(x, y), shortRows.getRGB(x, y), "pixel " + x + "," + y);
                twoColoursPastRows |= y >= height / 2 && expected.getRGB(x, y) != expected.getRGB(0, height - 1);
            }
        }
        assertTrue(twoColoursPastRows, "the fixture has nothing past /Rows to check");
    }

    private static BufferedImage decodeFax(byte[] g4, int width, int height, int rows) {
        Library library = new Library();
        DictionaryEntries decodeParms = new DictionaryEntries();
        decodeParms.put(FaxDecoder.K_KEY, -1);
        decodeParms.put(FaxDecoder.COLUMNS_KEY, width);
        decodeParms.put(FaxDecoder.ROWS_KEY, rows);
        DictionaryEntries entries = new DictionaryEntries();
        entries.put(new Name("Type"), new Name("XObject"));
        entries.put(new Name("Subtype"), new Name("Image"));
        entries.put(new Name("Width"), width);
        entries.put(new Name("Height"), height);
        entries.put(new Name("BitsPerComponent"), 1);
        entries.put(new Name("ColorSpace"), new Name("DeviceGray"));
        entries.put(new Name("Filter"), new Name("CCITTFaxDecode"));
        entries.put(new Name("DecodeParms"), decodeParms);
        GraphicsState graphicsState = new GraphicsState(new Shapes());
        graphicsState.setFillColor(Color.BLACK);
        return new ImageStream(library, entries, g4)
                .getImage(graphicsState, new Resources(library, new DictionaryEntries()));
    }
}
