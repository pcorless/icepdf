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

import org.icepdf.core.pobjects.graphics.GraphicsState;

import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import java.awt.Dimension;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.awt.image.Raster;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * GH-709: a JBIG2 image decoded at a reduced size.  The library builds the page's 1-bit bitmap; that bitmap is then
 * counted into coverage a block at a time, as {@link ReducedFaxDecoder} counts a CCITT image's rows, so a thin
 * stroke stays visible at a low zoom.  A stencil mask becomes the fill colour with the share of each pixel the mask
 * paints as alpha; a grey image, black and white averaged, after its /Decode array.  Anything else returns null,
 * and the caller draws the full decode.
 * <p>
 * The library has no public way to the bitmap, so it is reached by reflection (its jar is an automatic module,
 * which opens its packages).  Where that fails the library is asked for the page at the reduced size, through its
 * filtered resize: the same coverage, but measured at about ten times the allocation.
 */
final class ReducedJbig2Decoder extends JBig2Decoder {

    private static final Logger logger = Logger.getLogger(ReducedJbig2Decoder.class.getName());

    private final int factor;

    // true once read() has returned finished coverage rather than the library's resized page
    private boolean covered;

    /**
     * @param factor the reduction, a power of two
     */
    ReducedJbig2Decoder(ImageStream imageStream, GraphicsState graphicsState, int factor) {
        super(imageStream, graphicsState);
        this.factor = factor;
    }

    @Override
    public BufferedImage decode() {
        if (!ReducedFaxDecoder.isReducible(imageStream.getImageParams())) {
            return null;
        }
        return super.decode();
    }

    @Override
    protected BufferedImage read(ImageReader reader) throws IOException {
        if (BitmapAccess.AVAILABLE) {
            try {
                Object page = BitmapAccess.getPage.invoke(reader, 0);
                Object bitmap = BitmapAccess.getBitmap.invoke(page);
                BufferedImage image = coverage((byte[]) BitmapAccess.bytes.invoke(bitmap),
                        (Integer) BitmapAccess.width.invoke(bitmap), (Integer) BitmapAccess.height.invoke(bitmap),
                        (Integer) BitmapAccess.stride.invoke(bitmap));
                covered = true;
                return image;
            } catch (IllegalAccessException e) {
                logger.log(Level.FINE, "JBIG2 bitmap not reachable, reducing through the library", e);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException) {
                    throw (IOException) cause;
                }
                if (cause instanceof RuntimeException) {
                    throw (RuntimeException) cause;
                }
                if (cause instanceof Error) {
                    throw (Error) cause;
                }
                // the library's own checked JBIG2Exception: malformed data
                throw new IOException(cause);
            }
        }
        return super.read(reader);
    }

    /** Whether the page bitmap is reachable, so reductions are counted here rather than resized by the library. */
    static boolean isBitmapAccessible() {
        return BitmapAccess.AVAILABLE;
    }

    /**
     * The page's packed bitmap, a set bit black, counted into coverage at this decoder's factor.
     */
    private BufferedImage coverage(byte[] bytes, int bitmapWidth, int bitmapHeight, int stride) {
        ImageParams params = imageStream.getImageParams();
        // Under the default /Decode a black sample is black in a grey image and paints in a stencil; [1 0] swaps it
        boolean setBitMarks = params.getDecode()[0] == 0.0f;
        boolean stencil = params.isImageMask();
        Color fill = stencil && graphicsState != null ? graphicsState.getFillColor() : null;
        ReducedFaxDecoder.Coverage coverage = new ReducedFaxDecoder.Coverage(params.getWidth(), params.getHeight(),
                factor, fill != null ? fill.getRGB() : 0xFF000000, setBitMarks, stencil);
        for (int y = 0; y < bitmapHeight; y++) {
            coverage.addRow(bytes, y * stride, bitmapWidth);
        }
        return coverage.finish();
    }

    /**
     * Reflective access to the library's page bitmap: {@code JBIG2ImageReader.getPage(int)}, private, and
     * {@code JBIG2Page.getBitmap()}, protected in a package-private class, then the public {@code Bitmap} getters.
     * Reading the bitmap this way also skips the library's page cache.
     */
    private static final class BitmapAccess {
        static final Method getPage;
        static final Method getBitmap;
        static final Method bytes;
        static final Method width;
        static final Method height;
        static final Method stride;
        static final boolean AVAILABLE;

        static {
            Method[] methods = new Method[6];
            boolean available = false;
            try {
                Class<?> reader = Class.forName("org.apache.pdfbox.jbig2.JBIG2ImageReader");
                Class<?> page = Class.forName("org.apache.pdfbox.jbig2.JBIG2Page");
                Class<?> bitmap = Class.forName("org.apache.pdfbox.jbig2.Bitmap");
                methods[0] = reader.getDeclaredMethod("getPage", int.class);
                methods[1] = page.getDeclaredMethod("getBitmap");
                methods[0].setAccessible(true);
                methods[1].setAccessible(true);
                methods[2] = bitmap.getMethod("getByteArray");
                methods[3] = bitmap.getMethod("getWidth");
                methods[4] = bitmap.getMethod("getHeight");
                methods[5] = bitmap.getMethod("getRowStride");
                available = true;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                // absent library, a renamed method or a closed package: the render-size path still works
                logger.log(Level.FINE, "JBIG2 bitmap access unavailable", e);
            }
            getPage = methods[0];
            getBitmap = methods[1];
            bytes = methods[2];
            width = methods[3];
            height = methods[4];
            stride = methods[5];
            AVAILABLE = available;
        }
    }

    /**
     * For the fallback: asks for the page at the reduced size, rounded up as the other reduced decoders round.  Not by source
     * subsampling: the library then keeps one pixel in each block and drops the rest, losing thin strokes
     * (GH-608); a render size goes through its filtered resize.
     */
    @Override
    protected ImageReadParam readParam(ImageReader reader) {
        ImageReadParam param = reader.getDefaultReadParam();
        if (!param.canSetSourceRenderSize()) {
            return null;
        }
        ImageParams params = imageStream.getImageParams();
        param.setSourceRenderSize(new Dimension(ReducedDecode.reduced(params.getWidth(), factor),
                ReducedDecode.reduced(params.getHeight(), factor)));
        return param;
    }

    @Override
    protected BufferedImage finish(BufferedImage image, ImageParams params) {
        if (covered) {
            return image;
        }
        // no render size, so read at full size: no saving, and the caller draws the full decode
        if (image == null || image.getWidth() > ReducedDecode.reduced(params.getWidth(), factor)) {
            return null;
        }
        // the library's samples: 0 black, the maximum white, as the full read's 1-bit 0 and 1
        Raster raster = image.getRaster();
        int max = (1 << image.getColorModel().getComponentSize(0)) - 1;
        int width = image.getWidth();
        int height = image.getHeight();
        // Under the default /Decode a sample of 0 is black in a grey image and paints in a stencil; [1 0] swaps it
        boolean inverted = params.getDecode()[0] != 0.0f;
        boolean stencil = params.isImageMask();
        Color fill = stencil && graphicsState != null ? graphicsState.getFillColor() : null;
        // one byte a pixel, as ReducedFaxDecoder: grey levels, or the fill colour at 256 levels of alpha
        BufferedImage out = ReducedFaxDecoder.levels(width, height,
                stencil ? (fill != null ? fill.getRGB() : 0xFF000000) : null);
        byte[] pixels = ((DataBufferByte) out.getRaster().getDataBuffer()).getData();
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            raster.getSamples(0, y, width, 1, 0, row);
            for (int x = 0; x < width; x++) {
                // how white the library's pixel is, 0 to 255
                int white = (row[x] * 255 + max / 2) / max;
                int level = inverted ? 255 - white : white;
                pixels[y * width + x] = (byte) (stencil ? 255 - level : level);
            }
        }
        return out;
    }
}
