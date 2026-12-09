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
import org.icepdf.core.pobjects.Document;
import org.icepdf.core.pobjects.Name;
import org.icepdf.core.pobjects.Page;
import org.icepdf.core.pobjects.Reference;
import org.icepdf.core.pobjects.graphics.GraphicsState;
import org.icepdf.core.pobjects.graphics.Shapes;
import org.icepdf.core.pobjects.graphics.images.references.ImagePool;
import org.icepdf.core.util.GraphicsRenderingHints;
import org.icepdf.core.util.Library;
import org.icepdf.core.util.updater.writeables.image.FaxEncoder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GH-625: a big image drawn small is decoded reduced: a box filter of the full decode, which is
 * kept apart from the full image in the pool and gives way to it when the image is drawn large.
 */
class ReducedDecodeTest {

    private static final Reference IMAGE = new Reference(5, 0);
    private static final int PAGE = 200;

    private final List<Document> documents = new ArrayList<>();

    @AfterEach
    void tearDown() {
        System.clearProperty(ReducedDecode.THRESHOLD_PROPERTY);
        System.clearProperty(ReducedDecode.BILEVEL_THRESHOLD_PROPERTY);
        System.clearProperty(ReducedDecode.ENABLED_PROPERTY);
        documents.forEach(Document::dispose);
    }

    @DisplayName("the reduction leaves at least two source pixels per device pixel, as a power of two")
    @Test
    void factor() {
        assertEquals(1, ReducedDecode.factorFor(1000, 1000, 1000, 1000));
        assertEquals(1, ReducedDecode.factorFor(1000, 1000, 300, 300));
        assertEquals(2, ReducedDecode.factorFor(1000, 1000, 250, 250));
        assertEquals(4, ReducedDecode.factorFor(1000, 1000, 100, 100));
        assertEquals(2, ReducedDecode.factorFor(1000, 1000, 100, 250), "the less reduced direction rules");
        assertEquals(ReducedDecode.MAX_FACTOR, ReducedDecode.factorFor(100000, 100000, 1, 1));
        assertEquals(1, ReducedDecode.factorFor(1000, 1000, 0, 0));
    }

    @DisplayName("DeviceRGB 8: the reduced decode is the full decode box filtered")
    @Test
    void rgb() throws Exception {
        assertBoxFiltered("/DeviceRGB", 8, 3, null);
    }

    @DisplayName("DeviceGray 8, with an inverting decode array")
    @Test
    void grayInverted() throws Exception {
        assertBoxFiltered("/DeviceGray /Decode [1 0]", 8, 1, null);
    }

    @DisplayName("DeviceGray 1 bit, rows padded to a byte")
    @Test
    void grayOneBit() throws Exception {
        assertBoxFiltered("/DeviceGray", 1, 1, null);
    }

    @DisplayName("Indexed: the palette colours are averaged, not the indices")
    @Test
    void indexed() throws Exception {
        assertBoxFiltered("[/Indexed /DeviceRGB 3 <FF000000FF000000FFFFFFFF>]", 8, 1, 4);
    }

    @DisplayName("DeviceCMYK: through the same per-pixel conversion as the full decode")
    @Test
    void cmyk() throws Exception {
        assertBoxFiltered("/DeviceCMYK", 8, 4, null);
    }

    @DisplayName("16 bit RGB goes through the per-pixel conversion too")
    @Test
    void rgbSixteenBit() throws Exception {
        assertBoxFiltered("/DeviceRGB", 16, 3, null);
    }

    @DisplayName("DeviceCMYK with an inverting decode array")
    @Test
    void cmykInverted() throws Exception {
        assertBoxFiltered("/DeviceCMYK /Decode [1 0 1 0 1 0 1 0]", 8, 4, null);
    }

    @DisplayName("16 bit RGB with a partial decode range")
    @Test
    void rgbSixteenBitPartialDecode() throws Exception {
        assertBoxFiltered("/DeviceRGB /Decode [0 0.5 0 1 0.2 0.8]", 16, 3, null);
    }

    @DisplayName("Lab: samples decode into L*a*b* units, the colour space's default range")
    @Test
    void lab() throws Exception {
        assertBoxFiltered("[/Lab << /WhitePoint [0.9505 1 1.089] /Range [-100 100 -100 100] >>]", 8, 3, null);
    }

    @DisplayName("DeviceGray 4 bit with an inverting decode array")
    @Test
    void grayFourBitInverted() throws Exception {
        assertBoxFiltered("/DeviceGray /Decode [1 0]", 4, 1, null);
    }

    @DisplayName("DeviceGray 8 with a partial decode range")
    @Test
    void grayPartialDecode() throws Exception {
        assertBoxFiltered("/DeviceGray /Decode [0.2 0.8]", 8, 1, null);
    }

    @DisplayName("only big, unmasked images are candidates")
    @Test
    void candidates() throws Exception {
        Document big = document(imagePdf("/DeviceRGB", 8, 3, 2100, 2000, null, ""));
        assertTrue(ReducedDecode.isCandidate(image(big)), "2100x2000 is over 16MB decoded");
        Document small = document(imagePdf("/DeviceRGB", 8, 3, 300, 300, null, ""));
        assertFalse(ReducedDecode.isCandidate(image(small)));
        Document masked = document(imagePdf("/DeviceRGB", 8, 3, 2100, 2000, null, " /SMask 5 0 R"));
        assertFalse(ReducedDecode.isCandidate(image(masked)), "a masked image decodes in full");
        System.setProperty(ReducedDecode.ENABLED_PROPERTY, "false");
        assertFalse(ReducedDecode.isCandidate(image(big)));
    }

    @DisplayName("JPEG 2000 has a lower threshold, 4MB, and palette images aren't candidates")
    @Test
    void jpxCandidates() throws Exception {
        byte[] data = new byte[16];
        // 1100 x 1000 is 4.4MB decoded: under the general threshold, over the JPEG 2000 one
        assertTrue(ReducedDecode.isCandidate(image(document(pdf(
                "/Width 1100 /Height 1000 /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /JPXDecode", data)))));
        assertFalse(ReducedDecode.isCandidate(image(document(imagePdf("/DeviceRGB", 8, 3, 1100, 1000, null, "")))),
                "a Flate image that size is not");
        assertFalse(ReducedDecode.isCandidate(image(document(pdf(
                "/Width 1100 /Height 1000 /Filter /JPXDecode", data)))), "no /ColorSpace: the JP2 may hold a palette");
        assertFalse(ReducedDecode.isCandidate(image(document(pdf(
                "/Width 1100 /Height 1000 /ColorSpace [/Indexed /DeviceRGB 1 <FF000000FF00>] /BitsPerComponent 8"
                        + " /Filter /JPXDecode", data)))), "indices can't be averaged");
        assertFalse(ReducedDecode.isCandidate(image(document(pdf(
                "/Width 900 /Height 900 /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /JPXDecode", data)))),
                "3.1MB is under it");
    }

    @DisplayName("CCITT and JBIG2 have a lower threshold, 4MB")
    @Test
    void bilevelCandidates() throws Exception {
        byte[] data = new byte[16];
        // 1100 x 1000 is 4.4MB decoded: under the general threshold, over the bilevel one
        assertTrue(ReducedDecode.isCandidate(image(document(pdf(
                "/Width 1100 /Height 1000 /ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /CCITTFaxDecode", data)))));
        assertTrue(ReducedDecode.isCandidate(image(document(pdf(
                "/Width 1100 /Height 1000 /ImageMask true /Filter /JBIG2Decode", data)))));
        assertFalse(ReducedDecode.isCandidate(image(document(imagePdf("/DeviceGray", 1, 1, 1100, 1000, null, "")))),
                "a Flate image that size is not");
        assertFalse(ReducedDecode.isCandidate(image(document(pdf(
                "/Width 900 /Height 900 /ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /CCITTFaxDecode", data)))),
                "3.1MB is under it");
    }

    @DisplayName("drawn small, the page keeps only a reduced image; drawn large, the full image replaces it")
    @Test
    void drawnSmallThenLarge() throws Exception {
        System.setProperty(ReducedDecode.THRESHOLD_PROPERTY, "1");
        Document document = document(imagePdf("/DeviceRGB", 8, 3, 1024, 1024, null, ""));
        ImagePool pool = document.getCatalog().getLibrary().getImagePool();

        paint(document, 0.25f);
        BufferedImage reduced = pool.getReduced(IMAGE);
        assertNotNull(reduced, "drawn at 50px: a reduced decode");
        assertEquals(128, reduced.getWidth(), "1024 / 8: still two source pixels per device pixel");
        assertNull(pool.get(IMAGE), "and no full decode");

        paint(document, 2f);
        assertNotNull(pool.get(IMAGE), "drawn at 400px the image is decoded in full");
        assertNull(pool.getReduced(IMAGE), "which replaces the reduced one");

        paint(document, 0.25f);
        assertNull(pool.getReduced(IMAGE), "the full image serves the small drawing too");
    }

    @DisplayName("drawn small, reduced and full decodes paint the same page within a level or two")
    @Test
    void samePage() throws Exception {
        assertSamePage(imagePdf("/DeviceRGB", 8, 3, 1024, 1024, null, ""));
    }

    @DisplayName("a gray JPEG drawn small is no lighter reduced: its colour comes from drawing it, not getRGB")
    @Test
    void grayJpegSamePage() throws Exception {
        BufferedImage source = new BufferedImage(800, 800, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = source.createGraphics();
        for (int x = 0; x < 800; x++) {
            g.setColor(new java.awt.Color(x * 255 / 799, x * 255 / 799, x * 255 / 799));
            g.drawLine(x, 0, x, 799);
        }
        g.dispose();
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(source, "jpeg", jpeg);
        assertSamePage(pdf("/Width 800 /Height 800 /ColorSpace /DeviceGray /BitsPerComponent 8 /Filter /DCTDecode",
                jpeg.toByteArray()));
    }

    @DisplayName("a CCITT grey image drawn small paints the same page reduced")
    @Test
    void ccittSamePage() throws Exception {
        assertSamePage(faxPdf(1024, 1024, fax(1024, 1024), "", ""));
    }

    @DisplayName("a CCITT image over the decoder's size limit stays reduced at any zoom: the full decode would shrink it"
            + " by nearest neighbour, and, pooled, would be drawn at every zoom after")
    @Test
    void oversizedCcittIsNeverDecodedInFull() throws Exception {
        System.setProperty(ReducedDecode.BILEVEL_THRESHOLD_PROPERTY, "1");
        // wide and short, so the zoom alone never asks for a reduction
        int width = AbstractImageDecoder.maxImageWidth + 10;
        int height = 40;
        Document document = document(pdf("/Width " + width + " /Height " + height + " /ImageMask true"
                + " /Filter /CCITTFaxDecode /DecodeParms << /K -1 /Columns " + width + " /Rows " + height + " >>",
                fax(width, height)));
        Page page = document.getPageTree().getPage(0);
        page.init();
        assertEquals(1, ReducedDecode.factorFor(width, height, PAGE * 4, PAGE * 4));
        assertEquals(2, ReducedDecode.minimumFactor(image(document)));
        ImagePool pool = document.getCatalog().getLibrary().getImagePool();
        paint(document, 4f);
        assertNull(pool.get(IMAGE), "no full decode");
        BufferedImage reduced = pool.getReduced(IMAGE);
        assertNotNull(reduced, "reduced by two instead");
        assertEquals(ReducedDecode.reduced(width, 2), reduced.getWidth());
        Document small = document(faxPdf(1024, 1024, fax(1024, 1024), "", ""));
        assertEquals(1, ReducedDecode.minimumFactor(image(small)), "an image under the limit has no minimum");
    }

    @DisplayName("a CCITT stencil mask drawn small paints the same page reduced, in its fill colour")
    @Test
    void ccittStencilSamePage() throws Exception {
        assertSamePage(pdf("/Width 1024 /Height 1024 /ImageMask true /Filter /CCITTFaxDecode"
                + " /DecodeParms << /K -1 /Columns 1024 /Rows 1024 >>", fax(1024, 1024), "0.13 0.38 0.75 rg "));
    }

    @DisplayName("a JBIG2 stencil mask drawn small paints the same page reduced, in its fill colour")
    @Test
    void jbig2StencilSamePage() throws Exception {
        // the library's Gaussian is softer than the box filter the full decode is drawn through
        assertSamePage(pdf("/Width 1024 /Height 1024 /ImageMask true /Filter /JBIG2Decode", jbig2(1024, 1024),
                "0.13 0.38 0.75 rg "), 6, 24);
    }

    private void assertSamePage(byte[] pdf) throws Exception {
        assertSamePage(pdf, 2, 24);
    }

    private void assertSamePage(byte[] pdf, double maxMean, int maxWorst) throws Exception {
        System.setProperty(ReducedDecode.THRESHOLD_PROPERTY, "1");
        System.setProperty(ReducedDecode.BILEVEL_THRESHOLD_PROPERTY, "1");
        Document document = document(pdf);
        BufferedImage reduced = paint(document, 0.25f);
        assertNotNull(document.getCatalog().getLibrary().getImagePool().getReduced(IMAGE), "drawn reduced");
        System.setProperty(ReducedDecode.ENABLED_PROPERTY, "false");
        BufferedImage full = paint(document(pdf), 0.25f);
        double total = 0;
        int worst = 0;
        for (int y = 0; y < full.getHeight(); y++) {
            for (int x = 0; x < full.getWidth(); x++) {
                int d = maxChannelDifference(full.getRGB(x, y), reduced.getRGB(x, y));
                total += d;
                worst = Math.max(worst, d);
            }
        }
        double mean = total / (full.getWidth() * full.getHeight());
        assertTrue(mean < maxMean, "mean difference " + mean);
        assertTrue(worst < maxWorst, "worst difference " + worst);
    }

    @DisplayName("JPEG: decoded whole and box filtered, so thin lines survive")
    @Test
    void jpeg() throws Exception {
        int width = 203;
        int height = 141;
        BufferedImage source = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = source.createGraphics();
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, width, height);
        g.setColor(java.awt.Color.BLACK);
        for (int x = 3; x < width; x += 9) {
            g.drawLine(x, 0, x, height);
        }
        g.dispose();
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(source, "jpeg", jpeg);
        Document document = document(pdf("/Width " + width + " /Height " + height
                + " /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode", jpeg.toByteArray()));
        assertCloseToBoxFiltered(document, width, height);
    }

    @DisplayName("JPEG 2000: the reader drops two resolution levels for a reduction of 4")
    @Test
    void jpeg2000() throws Exception {
        byte[] codestream = java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get(getClass().getResource("/jpx/reduce.j2k").toURI()));
        Document document = document(pdf("/Width 96 /Height 96 /ColorSpace /DeviceRGB /BitsPerComponent 8"
                + " /Filter /JPXDecode", codestream));
        Page page = document.getPageTree().getPage(0);
        page.init();
        BufferedImage reduced = image(document).getReducedImage(null, page.getResources(), 4);
        assertNotNull(reduced);
        assertEquals(24, reduced.getWidth());
        assertEquals(24, reduced.getHeight());

        // the wavelet's own low-pass (bit-exact with OpenJPEG -r 2 in jpx-imageio), not a box filter
        javax.imageio.stream.ImageInputStream in = javax.imageio.ImageIO.createImageInputStream(
                new java.io.ByteArrayInputStream(codestream));
        javax.imageio.ImageReader reader = javax.imageio.ImageIO.getImageReaders(in).next();
        reader.setInput(in);
        javax.imageio.ImageReadParam param = reader.getDefaultReadParam();
        param.setSourceSubsampling(4, 4, 0, 0);
        java.awt.image.Raster expected = reader.readRaster(0, param);
        reader.dispose();
        for (int y = 0; y < 24; y++) {
            for (int x = 0; x < 24; x++) {
                int argb = reduced.getRGB(x, y);
                int rgb = expected.getSample(x, y, 0) << 16 | expected.getSample(x, y, 1) << 8 | expected.getSample(x, y, 2);
                assertTrue(maxChannelDifference(argb, rgb) <= 1, "at " + x + "," + y);
            }
        }
    }

    /** The reduced decode by 4 is the right size, and the full decode box filtered, within rounding. */
    private void assertCloseToBoxFiltered(Document document, int width, int height) throws Exception {
        Page page = document.getPageTree().getPage(0);
        page.init();
        ImageStream image = image(document);
        BufferedImage full = image.getImage(null, page.getResources());
        BufferedImage reduced = image.getReducedImage(null, page.getResources(), 4);
        assertNotNull(reduced);
        assertEquals(ReducedDecode.reduced(width, 4), reduced.getWidth());
        assertEquals(ReducedDecode.reduced(height, 4), reduced.getHeight());
        for (int oy = 0; oy < reduced.getHeight(); oy++) {
            for (int ox = 0; ox < reduced.getWidth(); ox++) {
                int d = maxChannelDifference(boxAverage(full, ox * 4, oy * 4, 4), reduced.getRGB(ox, oy));
                assertTrue(d <= 2, "at " + ox + "," + oy + ": " + d);
            }
        }
    }

    /** The reduced decode, by 4 and by 8, against the full decode box filtered the same way. */
    @DisplayName("CCITT group 4: the reduced decode, a row at a time, is the full decode box filtered (GH-709)")
    @Test
    void ccitt() throws Exception {
        assertFaxBoxFiltered("");
    }

    @DisplayName("CCITT with BlackIs1 false, the default: every sample inverted")
    @Test
    void ccittBlackIs0() throws Exception {
        assertFaxBoxFiltered(" /BlackIs1 false");
    }

    @DisplayName("CCITT with an inverting decode array")
    @Test
    void ccittInvertingDecode() throws Exception {
        assertFaxBoxFiltered("", " /Decode [1 0]");
    }

    @DisplayName("big CCITT images, stencil masks included, are candidates")
    @Test
    void ccittCandidates() throws Exception {
        byte[] fax = fax(2100, 2000);
        Document big = document(faxPdf(2100, 2000, fax, "", ""));
        assertTrue(ReducedDecode.isCandidate(image(big)));
        Document stencil = document(pdf("/Width 2100 /Height 2000 /ImageMask true /Filter /CCITTFaxDecode"
                + " /DecodeParms << /K -1 /Columns 2100 /Rows 2000 >>", fax));
        assertTrue(ReducedDecode.isCandidate(image(stencil)), "a stencil mask reduces to coverage");
    }

    @DisplayName("a CCITT stencil mask reduces to the fill colour, with the share of each block it paints as alpha")
    @Test
    void ccittStencil() throws Exception {
        assertStencilCoverage("", "");
    }

    @DisplayName("a CCITT stencil mask with BlackIs1 true")
    @Test
    void ccittStencilBlackIs1() throws Exception {
        assertStencilCoverage(" /BlackIs1 true", "");
    }

    @DisplayName("a CCITT stencil mask with an inverting decode array paints the other samples")
    @Test
    void ccittStencilInvertingDecode() throws Exception {
        assertStencilCoverage("", " /Decode [1 0]");
    }

    private void assertStencilCoverage(String decodeParms, String extra) throws Exception {
        int width = 101;
        int height = 67;
        Document document = document(pdf("/Width " + width + " /Height " + height + " /ImageMask true" + extra
                + " /Filter /CCITTFaxDecode /DecodeParms << /K -1 /Columns " + width + " /Rows " + height
                + decodeParms + " >>", fax(width, height)));
        Page page = document.getPageTree().getPage(0);
        page.init();
        ImageStream image = image(document);
        GraphicsState graphicsState = new GraphicsState((Shapes) null);
        Color fill = new Color(0x20, 0x60, 0xC0);
        graphicsState.setFillColor(fill);
        BufferedImage full = image.getImage(graphicsState, page.getResources());
        assertNotNull(full);
        for (int factor : new int[]{2, 4, 8}) {
            BufferedImage reduced = image.getReducedImage(graphicsState, page.getResources(), factor);
            assertNotNull(reduced, "by " + factor);
            assertEquals(ReducedDecode.reduced(width, factor), reduced.getWidth());
            assertEquals(ReducedDecode.reduced(height, factor), reduced.getHeight());
            boolean partial = false;
            for (int oy = 0; oy < reduced.getHeight(); oy++) {
                for (int ox = 0; ox < reduced.getWidth(); ox++) {
                    int painted = 0;
                    int n = 0;
                    for (int y = oy * factor; y < Math.min(oy * factor + factor, height); y++) {
                        for (int x = ox * factor; x < Math.min(ox * factor + factor, width); x++) {
                            int argb = full.getRGB(x, y);
                            if ((argb >>> 24) != 0) {
                                assertEquals(fill.getRGB(), argb, "the full decode paints the fill");
                                painted++;
                            }
                            n++;
                        }
                    }
                    int argb = reduced.getRGB(ox, oy);
                    int alpha = argb >>> 24;
                    String at = decodeParms + extra + " by " + factor + " at " + ox + "," + oy;
                    assertTrue(Math.abs(alpha - Math.round(255f * painted / n)) <= 1, at + ": alpha " + alpha
                            + " for " + painted + " of " + n);
                    if (alpha != 0) {
                        // not darkened toward the unpainted pixels' colour, as averaging un-premultiplied would
                        assertEquals(fill.getRGB() & 0xFFFFFF, argb & 0xFFFFFF, at);
                    }
                    partial |= alpha > 0 && alpha < 255;
                }
            }
            assertTrue(partial, "thin lines give partial coverage by " + factor);
        }
    }

    @DisplayName("JBIG2: the library's filtered read at the reduced size keeps the tone and the thin strokes")
    @Test
    void jbig2() throws Exception {
        assertJbig2Reduced("");
    }

    @DisplayName("JBIG2 with an inverting decode array")
    @Test
    void jbig2InvertingDecode() throws Exception {
        assertJbig2Reduced(" /Decode [1 0]");
    }

    @DisplayName("a JBIG2 stencil mask reduces to the fill colour, alpha where the grey image would be dark")
    @Test
    void jbig2Stencil() throws Exception {
        int width = 101;
        int height = 67;
        byte[] jbig2 = jbig2(width, height);
        Document grey = document(pdf("/Width " + width + " /Height " + height
                + " /ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /JBIG2Decode", jbig2));
        Document stencil = document(pdf("/Width " + width + " /Height " + height
                + " /ImageMask true /Filter /JBIG2Decode", jbig2));
        GraphicsState graphicsState = new GraphicsState((Shapes) null);
        Color fill = new Color(0x20, 0x60, 0xC0);
        graphicsState.setFillColor(fill);
        for (int factor : new int[]{2, 4, 8}) {
            Page greyPage = grey.getPageTree().getPage(0);
            greyPage.init();
            BufferedImage levels = image(grey).getReducedImage(null, greyPage.getResources(), factor);
            Page stencilPage = stencil.getPageTree().getPage(0);
            stencilPage.init();
            BufferedImage mask = image(stencil).getReducedImage(graphicsState, stencilPage.getResources(), factor);
            assertNotNull(mask, "by " + factor);
            assertEquals(levels.getWidth(), mask.getWidth());
            assertEquals(levels.getHeight(), mask.getHeight());
            for (int y = 0; y < mask.getHeight(); y++) {
                for (int x = 0; x < mask.getWidth(); x++) {
                    int argb = mask.getRGB(x, y);
                    int alpha = argb >>> 24;
                    assertEquals(255 - (levels.getRGB(x, y) & 0xFF), alpha, "by " + factor + " at " + x + "," + y);
                    if (alpha != 0) {
                        assertEquals(fill.getRGB() & 0xFFFFFF, argb & 0xFFFFFF);
                    }
                }
            }
        }
    }

    @DisplayName("JBIG2 reductions count the library's page bitmap, not its filtered resize")
    @Test
    void jbig2BitmapReached() {
        assertTrue(ReducedJbig2Decoder.isBitmapAccessible());
    }

    @DisplayName("JBIG2Globals that aren't globals are ignored: 10578.pdf points them at the page's content stream,"
            + " which jbig2-imageio 3.0.5 rejects")
    @Test
    void jbig2UnreadableGlobals() throws Exception {
        int width = 101;
        int height = 67;
        // object 4 is the page's content stream
        Document document = document(pdf("/Width " + width + " /Height " + height + " /ColorSpace /DeviceGray"
                + " /BitsPerComponent 1 /Filter /JBIG2Decode /DecodeParms << /JBIG2Globals 4 0 R >>",
                jbig2(width, height)));
        Page page = document.getPageTree().getPage(0);
        page.init();
        BufferedImage full = new JBig2Decoder(image(document), null).decode();
        assertNotNull(full);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                assertEquals(ink(x, y), full.getRGB(x, y) == 0xFF000000, "at " + x + "," + y);
            }
        }
    }

    @DisplayName("a JBIG2 page far larger than its image isn't decoded: a few header bytes can ask for a 2 GB bitmap")
    @Test
    void jbig2OversizedPage() throws Exception {
        assertTrue(JBig2Decoder.isPageSizeSane(101, 67, 101, 67));
        assertTrue(JBig2Decoder.isPageSizeSane(202, 134, 101, 67));
        assertFalse(JBig2Decoder.isPageSizeSane(203, 67, 101, 67));
        assertFalse(JBig2Decoder.isPageSizeSane(0xFFFFFFFFL, 0x7FFFFFFFL, 2550, 3300));
        assertFalse(JBig2Decoder.isPageSizeSane(0, 67, 101, 67));
        // the page declares four times the image's width and height
        Document document = document(pdf("/Width 100 /Height 60 /ColorSpace /DeviceGray /BitsPerComponent 1"
                + " /Filter /JBIG2Decode", jbig2(400, 240)));
        document.getPageTree().getPage(0).init();
        assertNull(new JBig2Decoder(image(document), null).decode());
    }

    @DisplayName("big JBIG2 images, stencil masks included, are candidates")
    @Test
    void jbig2Candidates() throws Exception {
        Document big = document(pdf("/Width 2100 /Height 2000 /ColorSpace /DeviceGray /BitsPerComponent 1"
                + " /Filter /JBIG2Decode", new byte[16]));
        assertTrue(ReducedDecode.isCandidate(image(big)));
        Document stencil = document(pdf("/Width 2100 /Height 2000 /ImageMask true /Filter /JBIG2Decode",
                new byte[16]));
        assertTrue(ReducedDecode.isCandidate(image(stencil)));
    }

    private void assertJbig2Reduced(String extra) throws Exception {
        int width = 101;
        int height = 67;
        Document document = document(pdf("/Width " + width + " /Height " + height + extra
                + " /ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /JBIG2Decode", jbig2(width, height)));
        Page page = document.getPageTree().getPage(0);
        page.init();
        ImageStream image = image(document);
        BufferedImage full = image.getImage(null, page.getResources());
        assertNotNull(full);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                // the fixture itself: black where the pattern inks, white under /Decode [1 0]
                assertEquals(ink(x, y) == extra.isEmpty(), full.getRGB(x, y) == 0xFF000000, "full at " + x + "," + y);
            }
        }
        double fullLevel = meanLevel(full);
        for (int factor : new int[]{2, 4, 8}) {
            BufferedImage reduced = image.getReducedImage(null, page.getResources(), factor);
            assertNotNull(reduced, "by " + factor);
            assertEquals(ReducedDecode.reduced(width, factor), reduced.getWidth());
            assertEquals(ReducedDecode.reduced(height, factor), reduced.getHeight());
            // the library filters with a Gaussian, wider than a box: softer, but the same tone, in the same place
            assertEquals(fullLevel, meanLevel(reduced), 6, "tone by " + factor);
            double aligned = 0;
            double shifted = 0;
            int n = 0;
            for (int oy = 1; oy < reduced.getHeight() - 1; oy++) {
                for (int ox = 1; ox < reduced.getWidth() - 1; ox++) {
                    int box = boxAverage(full, ox * factor, oy * factor, factor) & 0xFF;
                    int level = reduced.getRGB(ox, oy) & 0xFF;
                    aligned += Math.abs(box - level);
                    shifted += Math.abs((boxAverage(full, (ox + 1) * factor, oy * factor, factor) & 0xFF) - level);
                    n++;
                    if (box < 200 && extra.isEmpty()) {
                        assertTrue(level < 250, "a stroke dropped by " + factor + " at " + ox + "," + oy);
                    }
                }
            }
            assertTrue(aligned / n < 40, "mean difference from a box filter by " + factor + ": " + aligned / n);
            assertTrue(aligned < shifted, "not shifted by " + factor);
        }
    }

    private static double meanLevel(BufferedImage image) {
        double total = 0;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                total += image.getRGB(x, y) & 0xFF;
            }
        }
        return total / (image.getWidth() * image.getHeight());
    }

    private void assertFaxBoxFiltered(String decodeParms) throws Exception {
        assertFaxBoxFiltered(decodeParms, "");
    }

    private void assertFaxBoxFiltered(String decodeParms, String extra) throws Exception {
        // sizes that don't divide by the factor, or by 8, so edge blocks and row padding both show
        int width = 101;
        int height = 67;
        Document document = document(faxPdf(width, height, fax(width, height), decodeParms, extra));
        Page page = document.getPageTree().getPage(0);
        page.init();
        ImageStream image = image(document);
        BufferedImage full = image.getImage(null, page.getResources());
        assertNotNull(full);
        for (int factor : new int[]{2, 4, 8}) {
            BufferedImage reduced = image.getReducedImage(null, page.getResources(), factor);
            assertNotNull(reduced, "by " + factor);
            assertEquals(ReducedDecode.reduced(width, factor), reduced.getWidth());
            assertEquals(ReducedDecode.reduced(height, factor), reduced.getHeight());
            for (int oy = 0; oy < reduced.getHeight(); oy++) {
                for (int ox = 0; ox < reduced.getWidth(); ox++) {
                    int expected = boxAverage(full, ox * factor, oy * factor, factor);
                    int d = maxChannelDifference(expected, reduced.getRGB(ox, oy));
                    assertTrue(d <= 2, decodeParms + extra + " by " + factor + " at " + ox + "," + oy + ": "
                            + Integer.toHexString(expected) + " vs " + Integer.toHexString(reduced.getRGB(ox, oy)));
                }
            }
        }
    }

    /** The black-and-white test pattern: thin lines both ways, a diagonal and solid blocks. */
    private static boolean ink(int x, int y) {
        return x % 9 == 0 || y % 7 == 0 || x == y || (x / 13 + y / 11) % 5 == 0;
    }

    /**
     * The pattern as a PDF's embedded JBIG2 stream: a page information segment, then an immediate generic region
     * coded with MMR, which is group 4 fax coding, so {@link #fax} provides it.
     */
    private static byte[] jbig2(int width, int height) throws Exception {
        // MMR's set bit is black, the fax encoder's the other way round
        byte[] mmr = fax(width, height, true);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream data = new DataOutputStream(out);
        // page information (type 48): width, height, x and y resolution, flags, striping
        segmentHeader(data, 0, 48, 19);
        data.writeInt(width);
        data.writeInt(height);
        data.writeInt(0);
        data.writeInt(0);
        data.writeByte(0);
        data.writeShort(0);
        // immediate generic region (type 38): region information, then generic region flags (MMR) and the data
        segmentHeader(data, 1, 38, 17 + 1 + mmr.length);
        data.writeInt(width);
        data.writeInt(height);
        data.writeInt(0);
        data.writeInt(0);
        data.writeByte(0);
        data.writeByte(1);
        data.write(mmr);
        // end of page (type 49)
        segmentHeader(data, 2, 49, 0);
        data.flush();
        return out.toByteArray();
    }

    private static void segmentHeader(DataOutputStream data, int number, int type, int length) throws Exception {
        data.writeInt(number);
        data.writeByte(type);
        // no referred-to segments; a one-byte page association, page 1
        data.writeByte(0);
        data.writeByte(1);
        data.writeInt(length);
    }

    /** Group 4 data for a black-and-white pattern: thin lines both ways, a diagonal and solid blocks. */
    private static byte[] fax(int width, int height) throws Exception {
        return fax(width, height, false);
    }

    private static byte[] fax(int width, int height, boolean inverted) throws Exception {
        BufferedImage pattern = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_BINARY);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                pattern.setRGB(x, y, ink(x, y) != inverted ? 0xFF000000 : 0xFFFFFFFF);
            }
        }
        DictionaryEntries entries = new DictionaryEntries();
        entries.put(new Name("Width"), width);
        entries.put(new Name("Height"), height);
        ImageStream stream = new ImageStream(new Library(), entries, ByteBuffer.wrap(new byte[0]));
        stream.setDecodedImage(pattern);
        return new FaxEncoder(stream).encode().getRawBytes();
    }

    private static byte[] faxPdf(int width, int height, byte[] fax, String decodeParms, String extra) {
        return pdf("/Width " + width + " /Height " + height + " /ColorSpace /DeviceGray /BitsPerComponent 1" + extra
                + " /Filter /CCITTFaxDecode /DecodeParms << /K -1 /Columns " + width + " /Rows " + height
                + decodeParms + " >>", fax);
    }

    private void assertBoxFiltered(String colourSpace, int bpc, int components, Integer levels) throws Exception {
        // sizes that don't divide by the factor, so the edge blocks are partial
        int width = 101;
        int height = 67;
        Document document = document(imagePdf(colourSpace, bpc, components, width, height, levels, ""));
        Page page = document.getPageTree().getPage(0);
        page.init();
        ImageStream image = image(document);
        BufferedImage full = image.getImage(null, page.getResources());
        assertNotNull(full);
        for (int factor : new int[]{4, 8}) {
            BufferedImage reduced = image.getReducedImage(null, page.getResources(), factor);
            assertNotNull(reduced, colourSpace + " by " + factor);
            assertEquals(ReducedDecode.reduced(width, factor), reduced.getWidth());
            assertEquals(ReducedDecode.reduced(height, factor), reduced.getHeight());
            for (int oy = 0; oy < reduced.getHeight(); oy++) {
                for (int ox = 0; ox < reduced.getWidth(); ox++) {
                    int expected = boxAverage(full, ox * factor, oy * factor, factor);
                    int d = maxChannelDifference(expected, reduced.getRGB(ox, oy));
                    assertTrue(d <= 2, colourSpace + " by " + factor + " at " + ox + "," + oy + ": "
                            + Integer.toHexString(expected) + " vs " + Integer.toHexString(reduced.getRGB(ox, oy)));
                }
            }
        }
    }

    private static int boxAverage(BufferedImage image, int x0, int y0, int factor) {
        long r = 0, g = 0, b = 0;
        int n = 0;
        for (int y = y0; y < Math.min(y0 + factor, image.getHeight()); y++) {
            for (int x = x0; x < Math.min(x0 + factor, image.getWidth()); x++) {
                int argb = image.getRGB(x, y);
                r += (argb >> 16) & 0xFF;
                g += (argb >> 8) & 0xFF;
                b += argb & 0xFF;
                n++;
            }
        }
        return 0xFF000000 | (int) ((r + n / 2) / n) << 16 | (int) ((g + n / 2) / n) << 8 | (int) ((b + n / 2) / n);
    }

    private static int maxChannelDifference(int a, int b) {
        int d = 0;
        for (int shift = 0; shift < 24; shift += 8) {
            d = Math.max(d, Math.abs(((a >> shift) & 0xFF) - ((b >> shift) & 0xFF)));
        }
        return d;
    }

    private BufferedImage paint(Document document, float zoom) throws Exception {
        Page page = document.getPageTree().getPage(0);
        page.init();
        int size = Math.round(PAGE * zoom);
        BufferedImage canvas = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        try {
            page.paint(g, GraphicsRenderingHints.SCREEN, Page.BOUNDARY_CROPBOX, 0f, zoom);
        } finally {
            g.dispose();
        }
        return canvas;
    }

    private Document document(byte[] pdf) throws Exception {
        Document document = new Document();
        document.setByteArray(pdf, 0, pdf.length, null);
        documents.add(document);
        return document;
    }

    private static ImageStream image(Document document) {
        return (ImageStream) document.getCatalog().getLibrary().getObject(IMAGE);
    }

    /**
     * A one page PDF drawing a {@code width x height} Flate image, object 5, over the whole page.
     * The samples are a pattern with edges, stripes and gradients, so averaging shows.
     */
    private static byte[] imagePdf(String colourSpace, int bpc, int components, int width, int height,
                                   Integer levels, String extra) throws Exception {
        int rowBytes = (width * components * bpc + 7) / 8;
        byte[] samples = new byte[rowBytes * height];
        int max = (1 << bpc) - 1;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                for (int c = 0; c < components; c++) {
                    int v;
                    if (levels != null) {
                        v = ((x / 3) + (y / 5)) % levels;
                    } else if (bpc == 1) {
                        v = ((x + y) % 3 == 0 || (x / 7) % 2 == 0) ? 1 : 0;
                    } else {
                        double t = c == 0 ? x / (double) width : c == 1 ? y / (double) height
                                : ((x * 7 + y * 3) % 17) / 16.0;
                        v = (int) Math.round(t * max);
                    }
                    put(samples, y * rowBytes, x * components + c, bpc, v);
                }
            }
        }
        ByteArrayOutputStream deflated = new ByteArrayOutputStream();
        try (DeflaterOutputStream out = new DeflaterOutputStream(deflated, new Deflater(1))) {
            out.write(samples);
        }
        return pdf("/Width " + width + " /Height " + height + " /ColorSpace " + colourSpace
                + " /BitsPerComponent " + bpc + extra + " /Filter /FlateDecode", deflated.toByteArray());
    }

    /** A one page PDF drawing image object 5, {@code dictionary} plus {@code data}, over the whole page. */
    private static byte[] pdf(String dictionary, byte[] data) {
        return pdf(dictionary, data, "");
    }

    /** As {@link #pdf(String, byte[])}, with {@code operators}, such as a fill colour, before the image is drawn. */
    private static byte[] pdf(String dictionary, byte[] data, String operators) {
        List<String> objects = new ArrayList<>();
        objects.add("<< /Type /Catalog /Pages 2 0 R >>");
        objects.add("<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
        objects.add("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 " + PAGE + " " + PAGE + "]"
                + " /Resources << /XObject << /Im1 5 0 R >> >> /Contents 4 0 R >>");
        String content = "q " + operators + PAGE + " 0 0 " + PAGE + " 0 0 cm /Im1 Do Q";
        objects.add("<< /Length " + content.length() + " >>\nstream\n" + content + "\nendstream");
        objects.add("<< /Type /XObject /Subtype /Image " + dictionary + " /Length " + data.length + " >>\nstream\n"
                + new String(data, StandardCharsets.ISO_8859_1) + "\nendstream");

        StringBuilder pdf = new StringBuilder("%PDF-1.7\n");
        List<Integer> offsets = new ArrayList<>();
        for (int i = 0; i < objects.size(); i++) {
            offsets.add(pdf.length());
            pdf.append(i + 1).append(" 0 obj\n").append(objects.get(i)).append("\nendobj\n");
        }
        int xref = pdf.length();
        pdf.append("xref\n0 ").append(objects.size() + 1).append("\n0000000000 65535 f \n");
        for (int offset : offsets) {
            pdf.append(String.format("%010d 00000 n \n", offset));
        }
        pdf.append("trailer\n<< /Size ").append(objects.size() + 1).append(" /Root 1 0 R >>\nstartxref\n")
                .append(xref).append("\n%%EOF\n");
        return pdf.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static void put(byte[] row, int offset, int index, int bpc, int value) {
        if (bpc == 8) {
            row[offset + index] = (byte) value;
        } else if (bpc == 16) {
            row[offset + index * 2] = (byte) (value >> 8);
            row[offset + index * 2 + 1] = (byte) value;
        } else {
            int bit = index * bpc;
            row[offset + (bit >> 3)] |= (byte) (value << (8 - bpc - (bit & 7)));
        }
    }
}
