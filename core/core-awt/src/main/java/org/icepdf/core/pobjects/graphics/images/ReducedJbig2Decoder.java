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
import java.awt.image.DataBufferInt;
import java.awt.image.Raster;

/**
 * GH-709: a JBIG2 image decoded at a reduced size.  The library still builds the page's 1-bit bitmap, but asked to
 * subsample it converts straight to the reduced size, skipping the full-size conversion that is most of a plain
 * read's peak.  It filters as it reduces, so its output is grey: coverage, which keeps thin strokes visible at a
 * low zoom.
 * <p>
 * That grey is mapped here, as {@link ReducedFaxDecoder} does for CCITT: a stencil mask becomes the fill colour
 * with the share of each pixel the mask paints as alpha, and a grey image takes its /Decode array.  Anything else
 * returns null, and the caller draws the full decode.
 */
final class ReducedJbig2Decoder extends JBig2Decoder {

    private final int factor;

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

    /**
     * Asks for the page at the reduced size, rounded up as the other reduced decoders round.  Not by source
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
        int colour = (fill != null ? fill.getRGB() : 0xFF000000) & 0xFFFFFF;
        BufferedImage out = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        int[] pixels = ((DataBufferInt) out.getRaster().getDataBuffer()).getData();
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            raster.getSamples(0, y, width, 1, 0, row);
            for (int x = 0; x < width; x++) {
                // how white the library's pixel is, 0 to 255
                int white = (row[x] * 255 + max / 2) / max;
                int level = inverted ? 255 - white : white;
                int argb;
                if (stencil) {
                    int alpha = 255 - level;
                    argb = alpha == 0 ? 0 : alpha << 24 | colour;
                } else {
                    argb = 0xFF000000 | level << 16 | level << 8 | level;
                }
                pixels[y * width + x] = argb;
            }
        }
        return out;
    }
}
