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
package org.icepdf.fx.ri.app;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Command-line arguments and link schemes, no toolkit. */
class ViewerAppTest {

    @DisplayName("an argument is a path or a file: URI; another URL or a blank is no file")
    @Test
    void argumentPaths() {
        assertEquals(abs("/tmp/a b.pdf"), ViewerApp.argumentPath("file:///tmp/a%20b.pdf"));
        assertEquals(abs("/tmp/x.pdf"), ViewerApp.argumentPath("/tmp/x.pdf"));
        assertNull(ViewerApp.argumentPath("https://example.com/x.pdf"));
        assertNull(ViewerApp.argumentPath("file://host:bad/%%"));
        assertNull(ViewerApp.argumentPath(" "));
        assertNull(ViewerApp.argumentPath("a\u0000b"));
    }

    @DisplayName("a relative path is made absolute against the folder the viewer started in")
    @Test
    void relativeArgument() {
        assertEquals(abs("rel.pdf"), ViewerApp.argumentPath("rel.pdf"));
        assertEquals(abs("rel.pdf"), ViewerApp.argumentPath("./a/../rel.pdf"));
    }

    @DisplayName("a file: URI may name localhost, carry a fragment or query, or not be escaped")
    @Test
    void fileUriForms() {
        assertEquals(abs("/tmp/x.pdf"), ViewerApp.argumentPath("file://localhost/tmp/x.pdf"));
        assertEquals(abs("/tmp/x.pdf"), ViewerApp.argumentPath("FILE:///tmp/x.pdf"));
        assertEquals(abs("/tmp/x.pdf"), ViewerApp.argumentPath("file:/tmp/x.pdf"));
        assertEquals(abs("/tmp/x.pdf"), ViewerApp.argumentPath("file:///tmp/x.pdf#page=3"));
        assertEquals(abs("/tmp/x.pdf"), ViewerApp.argumentPath("file:///tmp/x.pdf?a=b"));
        assertEquals(abs("/tmp/a b.pdf"), ViewerApp.argumentPath("file:///tmp/a b.pdf"));
        assertEquals(abs("/tmp/100% sure.pdf"), ViewerApp.argumentPath("file:///tmp/100% sure.pdf"));
        assertEquals(abs("/tmp/a b.pdf"), ViewerApp.argumentPath("file://localhost/tmp/a b.pdf"));
        assertEquals(abs("/tmp/\u00e9t\u00e9.pdf"), ViewerApp.argumentPath("file:///tmp/%C3%A9t%C3%A9.pdf"));
    }

    @DisplayName("a file: URI naming another host, or no path, is no local file (on Windows a host is a share)")
    @Test
    void fileUriNoLocalPath() {
        if (File.separatorChar == '/') {
            assertNull(ViewerApp.argumentPath("file://server/share/x.pdf"));
            assertNull(ViewerApp.argumentPath("file://server/share/a b.pdf"));
        }
        assertNull(ViewerApp.argumentPath("file:x.pdf"));
        assertNull(ViewerApp.argumentPath("file://"));
    }

    @DisplayName("Windows paths and file: URIs, on Windows")
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsArguments() {
        assertEquals(Path.of("C:\\Users\\me\\a b.pdf"), ViewerApp.argumentPath("C:\\Users\\me\\a b.pdf"));
        assertEquals(Path.of("C:\\Users\\me\\a b.pdf"), ViewerApp.argumentPath("C:/Users/me/a b.pdf"));
        assertEquals(Path.of("C:\\Users\\me\\a b.pdf"), ViewerApp.argumentPath("file:///C:/Users/me/a%20b.pdf"));
        assertEquals(Path.of("C:\\Users\\me\\a b.pdf"), ViewerApp.argumentPath("file:///C:/Users/me/a b.pdf"));
        assertEquals(Path.of("\\\\server\\share\\x.pdf"), ViewerApp.argumentPath("\\\\server\\share\\x.pdf"));
        assertEquals(Path.of("\\\\server\\share\\x.pdf"), ViewerApp.argumentPath("file://server/share/x.pdf"));
    }

    @DisplayName("handed-off arguments: files absolute, what names no file as it is, JavaFX named parameters left out")
    @Test
    void handOffArguments() {
        assertEquals(List.of(abs("rel.pdf").toString(), abs("/tmp/a b.pdf").toString(), "https://example.com/x.pdf"),
                ViewerApp.handOffArguments(new String[]{"rel.pdf", "file:///tmp/a%20b.pdf", "--theme=dark",
                        "https://example.com/x.pdf"}));
    }

    @DisplayName("a link's scheme, lower case, even when the link isn't escaped; none for a relative link")
    @Test
    void linkSchemes() {
        assertEquals("https", ViewerApp.linkScheme("HTTPS://example.com"));
        assertEquals("http", ViewerApp.linkScheme("http://example.com/a b"));
        assertEquals("mailto", ViewerApp.linkScheme("mailto:someone@example.com"));
        assertEquals("file", ViewerApp.linkScheme("file:///etc/passwd"));
        assertEquals("smb", ViewerApp.linkScheme("smb://server/share"));
        assertNull(ViewerApp.linkScheme("other.pdf"));
        assertNull(ViewerApp.linkScheme("../docs/page.html"));
        assertNull(ViewerApp.linkScheme(null));
    }

    /** The path as argumentPath gives it: absolute, so on Windows /tmp/x.pdf is on the current drive. */
    private static Path abs(String path) {
        return Path.of(path).toAbsolutePath().normalize();
    }
}
