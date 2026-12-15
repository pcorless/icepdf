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

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GH-707: the linearization parameters are read from a file's first bytes, and only from its first object.
 */
public class LinearizationParametersTest {

    private static byte[] head(String name) throws IOException {
        try (InputStream in = LinearizationParametersTest.class.getResourceAsStream(name)) {
            return in.readNBytes(4096);
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    public void aLinearizedFileGivesItsLengthAndFirstPageEnd() throws IOException {
        LinearizationParameters magazine = LinearizationParameters.read(head("/updater/CineplexMagazine-2020.pdf"));
        assertNotNull(magazine);
        assertEquals(8263223, magazine.getLength());
        assertEquals(110968, magazine.getFirstPageEnd());
        assertTrue(magazine.isCurrent(8263223));
        assertFalse(magazine.isCurrent(8263223 + 1000), "updated since it was linearized");
        assertNotNull(LinearizationParameters.read(head("/updater/DSCP73_om_en.pdf")));
    }

    @Test
    public void onlyTheFirstObjectCounts() {
        assertNotNull(LinearizationParameters.read(bytes(
                "%PDF-1.6\r%âãÏÓ\r\n12 0 obj\r<</Linearized 1/L 5000/O 14/E 3000/N 2/T 4800"
                        + "/H [ 500 200]>>\rendobj\r")), "CR line ends and no spaces");
        assertNull(LinearizationParameters.read(bytes(
                "%PDF-1.7\n1 0 obj\n<< /Type /Catalog >>\nendobj\n2 0 obj\n<< /Linearized 1 /L 5000 /E 3000 >>\n")),
                "a /Linearized that isn't the first object");
        assertNull(LinearizationParameters.read(bytes("%PDF-1.7\n1 0 obj\n<< /Type /Catalog >>\nendobj\n")),
                "not linearized");
        assertNull(LinearizationParameters.read(bytes("%PDF-1.7\n1 0 obj\n<< /Linearized 1 /L 5000 >>\n")),
                "no /E");
        assertNull(LinearizationParameters.read(bytes("1 0 obj\n<< /Linearized 1 /L 5000 /E 300 >>\n")),
                "no header");
        assertNull(LinearizationParameters.read(null));
    }

    @Test
    public void aFirstPageEndOutsideTheFileIsNotCurrent() {
        LinearizationParameters parameters = LinearizationParameters.read(bytes(
                "%PDF-1.7\n1 0 obj\n<< /Linearized 1 /L 5000 /E 9000 /Length 3 >>\n"));
        assertNotNull(parameters);
        assertEquals(5000, parameters.getLength(), "/Length isn't /L");
        assertFalse(parameters.isCurrent(5000));
    }
}
