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
package org.icepdf.core.util.updater.writeables.image;

import org.icepdf.core.pobjects.graphics.images.ImageStream;
import org.icepdf.core.pobjects.graphics.images.ImageUtility;

import java.awt.image.BufferedImage;

import static org.icepdf.core.pobjects.graphics.images.ImageDecoderFactory.*;

/**
 * When a modified BufferedImage needs to be written out this factory checks the ImageStreams dictionary and will
 * create a new encoded byte[] that best matches the color data of the original data.  Rough guide
 * <ul>
 *     <li>CCITTFAX_DECODE_FILTERS, JBIG2_DECODE_FILTERS -> CCITTFAX encoder</li>
 *     <li>DCT_DECODE_FILTERS -> JPEG (DCTDecode), JPX_DECODE_FILTERS -> JPEG 2000 (JPXDecode), for grey and RGB
 *     without alpha (GH-697); anything else they can't take -> png flate encoder</li>
 *     <li>fall back to raw raster encoding</li>
 * </ul>
 * The basic idea is that we are only writing images that have been altered by the redaction tooling. All images that
 * fall into this category have already to converted to rgb or grayscale colour space.  Because of the nature of
 * redacted output we have made some assumptions that some colour space information can be dropped and that image
 * quality should be maintained even if it results in a slightly larger output size.
 *
 * @since 7.2.0
 */
public class ImageEncoderFactory {

    public static ImageEncoder createEncodedImage(ImageStream imageStream) {
        // A decoded image may be held 8-bit indexed to save memory (ImageUtility.compactImage); the
        // encoders read samples by raster type, so hand them the plain grey or RGB equivalent.
        if (!imageStream.getImageParams().isImageMask()) {
            BufferedImage decoded = imageStream.getDecodedImage();
            BufferedImage unpacked = ImageUtility.unpackIndexed(decoded);
            if (unpacked != decoded) {
                imageStream.setDecodedImage(unpacked);
            }
        }
        switch (route(imageStream, imageStream.getDecodedImage())) {
            case STENCIL:
                return new StencilEncoder(imageStream);
            case FAX:
                return new FaxEncoder(imageStream);
            case DCT:
                return new DctEncoder(imageStream);
            case JPX:
                return new JpxEncoder(imageStream);
            case PREDICTOR:
                return new PredictorEncoder(imageStream);
            default:
                return new RasterEncoder(imageStream);
        }
    }

    /**
     * Whether writing this image back will change the filter it arrived with.
     * <p>
     * A burn re-encodes whatever it touches. A JPEG or JPEG 2000 normally goes back the way it came,
     * but a JBIG2 comes back as CCITT, and an image the lossy encoders can't take - black-and-white
     * content, or alpha from a colour-key mask - comes back as Flate. The redacted area is gone either
     * way and the rest of the image is intact, so this is not a redaction failure; but it is a real
     * change to the document, and a caller comparing before and after deserves to know it was expected.
     * <p>
     * Ask it after the burn and before the write. The encoder is chosen from the burned samples as well
     * as the filter, so asking before the burn can't see a page the burn left black and white; and the
     * encoders rewrite the dictionary, so asking after the write no longer sees the filter the image
     * arrived with. It takes the same route {@link #createEncodedImage} does, so the two can't disagree.
     *
     * @param imageStream burned image, not yet written
     * @return true when the image will be written with a different filter than it arrived with
     */
    public static boolean changesFilter(ImageStream imageStream) {
        BufferedImage decoded = imageStream.getDecodedImage();
        if (!imageStream.getImageParams().isImageMask()) {
            decoded = ImageUtility.unpackIndexed(decoded);
        }
        return !containsFilter(imageStream, route(imageStream, decoded).writes);
    }

    /**
     * The encoder an image goes to, and so the filter it is written with.
     */
    private enum Route {
        STENCIL(FLATE_DECODE_FILTERS),
        FAX(CCITTFAX_DECODE_FILTERS),
        DCT(DCT_DECODE_FILTERS),
        JPX(JPX_DECODE_FILTERS),
        PREDICTOR(FLATE_DECODE_FILTERS),
        RASTER(FLATE_DECODE_FILTERS);

        private final String[] writes;

        Route(String[] writes) {
            this.writes = writes;
        }
    }

    private static Route route(ImageStream imageStream, BufferedImage decoded) {
        // A stencil mask is one bit per pixel and has no colour space; it has to stay that way,
        // whatever it was filtered with, or the dictionary stops describing the samples.
        if (imageStream.getImageParams().isImageMask()) {
            return Route.STENCIL;
        }
        // A newly authored image - an annotation or signature appearance - has no original stream to
        // match, so there is no filter to route on.  The predictor encoder is the better of the two
        // lossless encoders for the line art and scans these tend to be.
        if (imageStream.getRawBytesLength() == 0) {
            return Route.PREDICTOR;
        }
        if (containsFilter(imageStream, CCITTFAX_DECODE_FILTERS) ||
                containsFilter(imageStream, JBIG2_DECODE_FILTERS)) {
            return Route.FAX;
        }
        // Kept as JPEG or JPEG 2000: Flate made a scanned page several times larger (GH-697). What the lossy
        // encoders can't take - black-and-white content, alpha - goes to the predictor encoder instead.
        if (containsFilter(imageStream, DCT_DECODE_FILTERS)) {
            return LossyEncoding.components(decoded) > 0 ? Route.DCT : Route.PREDICTOR;
        }
        if (containsFilter(imageStream, JPX_DECODE_FILTERS)) {
            return LossyEncoding.components(decoded) > 0 ? Route.JPX : Route.PREDICTOR;
        }
        return Route.RASTER;
    }

    private static final String[] FLATE_DECODE_FILTERS = new String[]{"FlateDecode", "/Fl", "Fl"};
}
