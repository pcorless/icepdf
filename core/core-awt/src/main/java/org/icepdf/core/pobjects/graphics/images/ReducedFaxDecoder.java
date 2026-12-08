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
import org.icepdf.core.pobjects.filters.CCITTFaxDecoder;
import org.icepdf.core.pobjects.graphics.DeviceGray;
import org.icepdf.core.pobjects.graphics.GraphicsState;
import org.icepdf.core.pobjects.graphics.ICCBased;
import org.icepdf.core.pobjects.graphics.PColorSpace;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.awt.image.IndexColorModel;
import java.util.Arrays;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * GH-709: a CCITT fax image decoded at a reduced size, a row at a time.  Each row the fax decoder finishes is
 * counted into per-block coverage straight away, so the full-size raster never exists: a scan drawn at 5% costs
 * its reduced image and one row, not its declared {@code /Width} x {@code /Height}.
 * <p>
 * Averaging gives coverage, so a thin stroke stays visible at a low zoom where dropping pixels would lose it
 * (GH-608).  Two kinds of image are reduced:
 * <ul>
 * <li>a stencil mask ({@code /ImageMask true}): the fill colour, with each pixel's alpha the share of its block
 * the mask paints;</li>
 * <li>a 1-bit {@code DeviceGray} (or ICC-based grey) image: each pixel the average of its block's black and
 * white, as {@link ReducedRasterDecoder}'s box filter gives it.</li>
 * </ul>
 * Anything else returns null, and the caller draws the full decode.
 */
final class ReducedFaxDecoder extends AbstractImageDecoder {

    private static final Logger logger = Logger.getLogger(ReducedFaxDecoder.class.getName());

    private final int factor;

    /**
     * @param factor the reduction, a power of two
     */
    ReducedFaxDecoder(ImageStream imageStream, GraphicsState graphicsState, int factor) {
        super(imageStream, graphicsState);
        this.factor = factor;
    }

    /**
     * True when {@code params} describe an image this decoder reduces: a stencil mask, or one bit of grey.  The
     * colour space is resolved against the page's resources, so this is asked at decode time.
     */
    static boolean isReducible(ImageParams params) {
        if (params.getBitsPerComponent() != 1) {
            return false;
        }
        if (params.isImageMask()) {
            return true;
        }
        PColorSpace colourSpace = params.getColourSpace();
        if (colourSpace instanceof ICCBased && ((ICCBased) colourSpace).getAlternate() != null) {
            // as the full decode does (ImageUtility.makeImageWithRasterFromBytes)
            colourSpace = ((ICCBased) colourSpace).getAlternate();
        }
        return colourSpace instanceof DeviceGray;
    }

    @Override
    public BufferedImage decode() {
        ImageParams params = imageStream.getImageParams();
        if (!isReducible(params)) {
            return null;
        }
        int width = params.getWidth();
        int height = params.getHeight();
        DictionaryEntries decodeParms = params.getDecodeParams();
        int k = params.getInt(decodeParms, FaxDecoder.K_KEY);
        boolean align = Boolean.TRUE.equals(params.getObject(decodeParms, FaxDecoder.ENCODED_BYTE_ALIGN_KEY));
        int columns = params.getInt(decodeParms, FaxDecoder.COLUMNS_KEY);
        int rows = params.getInt(decodeParms, FaxDecoder.ROWS_KEY);
        if (columns <= 0) {
            columns = width;
        }
        if (rows <= 0) {
            rows = height;
        }
        if (width <= 0 || height <= 0 || columns <= 0) {
            return null;
        }
        boolean blackIs1 = params.getBlackIs1(decodeParms);
        if (!blackIs1 && FaxDecoder.CHECK_PARENT_BLACK_IS_1) {
            blackIs1 = params.getBlackIs1(params.getEntries());
        }
        // The fax decoder sets 1 for black. With BlackIs1 false, the default, the full decode inverts every byte,
        // so a sample is 0 for black.  Under the default /Decode a sample of 0 is black in a grey image and
        // paints in a stencil mask; /Decode [1 0] swaps that.  Here it all comes down to what a set bit is.
        boolean setBitIsSample0 = !blackIs1;
        boolean sample0Marks = params.getDecode()[0] == 0.0f;
        boolean setBitMarks = setBitIsSample0 == sample0Marks;
        Coverage coverage;
        if (params.isImageMask()) {
            Color fill = graphicsState != null ? graphicsState.getFillColor() : null;
            coverage = new Coverage(width, height, factor, fill != null ? fill.getRGB() : 0xFF000000,
                    setBitMarks, true);
        } else {
            coverage = new Coverage(width, height, factor, 0xFF000000, setBitMarks, false);
        }

        byte[] data = imageStream.getDecodedStreamBytes(0);
        try {
            return decode(data, k, align, columns, rows, coverage);
        } catch (RuntimeException e) {
            // As the full decode does: an encoder can label group 4 data with the wrong /K, so try it as group 4.
            logger.log(Level.FINE, "Reduced CCITT decode failed for k " + k + ", trying group 4", e);
            try {
                coverage.reset();
                return decode(data, -1, align, columns, rows, coverage);
            } catch (RuntimeException again) {
                logger.log(Level.FINE, "Reduced CCITT decode failed, drawing the full decode", again);
                return null;
            }
        }
    }

    private static BufferedImage decode(byte[] data, int k, boolean align, int columns, int rows,
                                        Coverage coverage) {
        CCITTFaxDecoder decoder = new CCITTFaxDecoder(1, columns, rows);
        decoder.setAlign(align);
        decoder.setRowSink(row -> coverage.addRow(row, columns));
        byte[] row = new byte[(columns + 7) >> 3];
        if (k == 0) {
            decoder.decodeT41D(row, data, 0, rows);
        } else if (k > 0) {
            decoder.decodeT42D(row, data, 0, rows);
        } else {
            decoder.decodeT6(row, data, 0, rows);
        }
        return coverage.finish();
    }

    /**
     * Counts the set bits of each block of {@code factor x factor} pixels as rows arrive, and writes a row of the
     * reduced image each time a block of rows is complete.
     */
    static final class Coverage {
        private final int width;
        private final int height;
        private final int factor;
        private final int shift;
        private final int outWidth;
        private final boolean setBitMarks;
        private final boolean stencil;
        private final BufferedImage image;
        // one byte a pixel: how white for a grey image, the alpha for a stencil; a 1-bit full decode is an
        // eighth of a byte a pixel, so four bytes would cost more than the full decode below a reduction of 6
        private final byte[] out;
        private final int[] counts;
        private int rowsInBlock;
        private int rowsAdded;
        private int outY;

        /**
         * @param colour      a stencil's fill colour; a grey image's marked pixels are black
         * @param setBitMarks whether a set bit, as the fax decoder writes it, is a marked pixel
         * @param stencil     marked pixels are the colour over transparency, rather than black over white
         */
        Coverage(int width, int height, int factor, int colour, boolean setBitMarks, boolean stencil) {
            this.width = width;
            this.height = height;
            this.factor = factor;
            this.setBitMarks = setBitMarks;
            this.stencil = stencil;
            shift = Integer.numberOfTrailingZeros(factor);
            outWidth = ReducedDecode.reduced(width, factor);
            image = levels(outWidth, ReducedDecode.reduced(height, factor), stencil ? colour : null);
            out = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
            counts = new int[outWidth];
        }

        void reset() {
            Arrays.fill(counts, 0);
            Arrays.fill(out, (byte) 0);
            rowsInBlock = rowsAdded = outY = 0;
        }

        /**
         * Adds one decoded row, {@code columns} bits wide; the image takes its first {@code /Width} pixels, and
         * any past the row's end are unset.  Rows past {@code /Height} are ignored.
         */
        void addRow(byte[] row, int columns) {
            addRow(row, 0, columns);
        }

        /**
         * Adds one row of {@code columns} bits starting at {@code data[offset]}: a row of a packed bitmap.
         */
        void addRow(byte[] data, int offset, int columns) {
            if (rowsAdded >= height) {
                return;
            }
            int bits = Math.min(width, columns);
            int bytes = (bits + 7) >> 3;
            for (int b = 0; b < bytes; b++) {
                int value = data[offset + b] & 0xFF;
                if (value == 0) {
                    continue;
                }
                int x0 = b << 3;
                if (b == bytes - 1 && (bits & 7) != 0) {
                    // bits past the image's width don't count
                    value &= 0xFF00 >> (bits & 7);
                }
                if (value == 0xFF && shift >= 3) {
                    counts[x0 >> shift] += 8;
                    continue;
                }
                while (value != 0) {
                    int bit = Integer.numberOfLeadingZeros(value) - 24;
                    counts[(x0 + bit) >> shift]++;
                    value &= ~(0x80 >> bit);
                }
            }
            rowsAdded++;
            if (++rowsInBlock == factor) {
                emit();
            }
        }

        /**
         * The reduced image.  Rows the data didn't reach count as unset, as in the full decode's zeroed buffer.
         */
        BufferedImage finish() {
            while (rowsAdded < height) {
                rowsAdded++;
                if (++rowsInBlock == factor) {
                    emit();
                }
            }
            if (rowsInBlock > 0) {
                emit();
            }
            return image;
        }

        private void emit() {
            int offset = outY++ * outWidth;
            for (int ox = 0; ox < outWidth; ox++) {
                int n = rowsInBlock * Math.min(factor, width - (ox << shift));
                int marked = setBitMarks ? counts[ox] : n - counts[ox];
                // a grey image's level is the share unmarked (white); a stencil's alpha its complement, the share
                // marked, so the two agree exactly where they round
                int white = (255 * (n - marked) + n / 2) / n;
                out[offset + ox] = (byte) (stencil ? 255 - white : white);
                counts[ox] = 0;
            }
            rowsInBlock = 0;
        }
    }

    /**
     * An image of one byte a pixel: grey levels, or, for a stencil, {@code fill} at 256 levels of alpha.
     *
     * @param fill the stencil's fill colour, or null for a grey image
     */
    static BufferedImage levels(int width, int height, Integer fill) {
        if (fill == null) {
            return new BufferedImage(width, height, BufferedImage.TYPE_BYTE_INDEXED, ImageUtility.GRAY_256);
        }
        byte[] r = new byte[256];
        byte[] g = new byte[256];
        byte[] b = new byte[256];
        byte[] a = new byte[256];
        Arrays.fill(r, (byte) (fill >> 16));
        Arrays.fill(g, (byte) (fill >> 8));
        Arrays.fill(b, (byte) (int) fill);
        for (int i = 0; i < 256; i++) {
            a[i] = (byte) i;
        }
        return new BufferedImage(width, height, BufferedImage.TYPE_BYTE_INDEXED,
                new IndexColorModel(8, 256, r, g, b, a));
    }
}
