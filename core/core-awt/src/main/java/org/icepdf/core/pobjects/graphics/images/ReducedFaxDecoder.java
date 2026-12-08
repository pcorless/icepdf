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

import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * GH-709: a CCITT fax image decoded at a reduced size, a row at a time.  Each row the fax decoder finishes goes
 * straight into a box filter ({@link ReducedRasterDecoder.BoxFilter}), so the full-size raster never exists: a scan
 * drawn at 5% costs its reduced image and one row, not its declared {@code /Width} x {@code /Height}.
 * <p>
 * Averaging black and white gives grey, so a thin stroke stays visible at a low zoom where dropping pixels would
 * lose it (GH-608).  Only a plain grey image is reduced here: a 1-bit {@code DeviceGray} (or ICC-based grey) image
 * that isn't a stencil mask.  Anything else returns null, and the caller draws the full decode.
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
     * True when {@code params} describe an image this decoder reduces: one bit of grey, not a stencil mask.  The
     * colour space is resolved against the page's resources, so this is asked at decode time.
     */
    static boolean isReducible(ImageParams params) {
        if (params.isImageMask() || params.getBitsPerComponent() != 1) {
            return false;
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
        // so a sample is 0 for black; the 1-bit grey colour map then makes sample 0 black, or white under a
        // /Decode [1 0].  Here that comes down to which colour a set bit is.
        boolean defaultDecode = params.getDecode()[0] == 0.0f;
        int[] colours = defaultDecode ? ImageUtility.GRAY_1_BIT_INDEX_TO_RGB
                : ImageUtility.GRAY_1_BIT_INDEX_TO_RGB_REVERSED;
        int setBit = colours[blackIs1 ? 1 : 0];
        int clearBit = colours[blackIs1 ? 0 : 1];

        byte[] data = imageStream.getDecodedStreamBytes(0);
        try {
            return decode(data, k, align, columns, rows, width, height, setBit, clearBit);
        } catch (RuntimeException e) {
            // As the full decode does: an encoder can label group 4 data with the wrong /K, so try it as group 4.
            logger.log(Level.FINE, "Reduced CCITT decode failed for k " + k + ", trying group 4", e);
            try {
                return decode(data, -1, align, columns, rows, width, height, setBit, clearBit);
            } catch (RuntimeException again) {
                logger.log(Level.FINE, "Reduced CCITT decode failed, drawing the full decode", again);
                return null;
            }
        }
    }

    private BufferedImage decode(byte[] data, int k, boolean align, int columns, int rows, int width, int height,
                                 int setBit, int clearBit) {
        ReducedRasterDecoder.BoxFilter filter = new ReducedRasterDecoder.BoxFilter(width, height, factor);
        int[] argb = new int[width];
        int stride = (columns + 7) >> 3;
        int[] rowsAdded = new int[1];
        CCITTFaxDecoder decoder = new CCITTFaxDecoder(1, columns, rows);
        decoder.setAlign(align);
        decoder.setRowSink(row -> {
            if (rowsAdded[0] >= height) {
                return;
            }
            // a row is /Columns wide; the image takes its first /Width pixels, blank past the row's end
            for (int x = 0; x < width; x++) {
                int bit = x < columns ? (row[x >> 3] >> (7 - (x & 7))) & 1 : 0;
                argb[x] = bit != 0 ? setBit : clearBit;
            }
            filter.addRow(argb);
            rowsAdded[0]++;
        });
        byte[] row = new byte[stride];
        if (k == 0) {
            decoder.decodeT41D(row, data, 0, rows);
        } else if (k > 0) {
            decoder.decodeT42D(row, data, 0, rows);
        } else {
            decoder.decodeT6(row, data, 0, rows);
        }
        // rows the data didn't reach are blank in the full decode's zeroed buffer
        Arrays.fill(argb, clearBit);
        for (; rowsAdded[0] < height; rowsAdded[0]++) {
            filter.addRow(argb);
        }
        return filter.finish();
    }
}
