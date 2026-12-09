/*
 * Copyright 2006-2019 ICEsoft Technologies Canada Corp.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the
 * License. You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an "AS
 * IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 * express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */
package org.icepdf.core.pobjects.graphics.images;

import org.icepdf.core.pobjects.DictionaryEntries;
import org.icepdf.core.pobjects.Name;
import org.icepdf.core.pobjects.Stream;
import org.icepdf.core.pobjects.graphics.DeviceGray;
import org.icepdf.core.pobjects.graphics.GraphicsState;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URLClassLoader;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

public class JBig2Decoder extends AbstractImageDecoder {

    private static final Logger logger =
            Logger.getLogger(JBig2Decoder.class.getName());

    private static final String[] JBIG2_PDF_BOX = new String[]{
            "org.apache.pdfbox.jbig2.JBIG2ImageReader",
            "org.apache.pdfbox.jbig2.JBIG2ImageReaderSpi",
            "org.apache.pdfbox.jbig2.JBIG2Globals"};

    private static final Name JBIG2_GLOBALS_KEY = new Name("JBIG2Globals");

    // the JBIG2 library is optional; only warn about it being absent once per
    // JVM rather than for every JBIG2 image encountered.
    private static final AtomicBoolean jbig2LibraryMissingLogged = new AtomicBoolean(false);

    public JBig2Decoder(ImageStream imageStream, GraphicsState graphicsState) {
        super(imageStream, graphicsState);
    }

    @Override
    public BufferedImage decode() {

        BufferedImage tmpImage = null;

        ImageParams imageParams = imageStream.getImageParams();
        // get the decode params form the stream.  With /Filter [/JBIG2Decode] they come as an array,
        // /DecodeParms [<< /JBIG2Globals ... >>]; reading only the dictionary form lost the globals, and a page
        // whose text regions use symbols from them failed to decode, falling back to an all-black raw image.
        DictionaryEntries decodeParams = imageParams.getDecodeParams();
        Stream globalsStream = null;
        if (decodeParams != null) {
            Object jbigGlobals = imageParams.getObject(decodeParams, JBIG2_GLOBALS_KEY);
            if (jbigGlobals instanceof Stream) {
                globalsStream = (Stream) jbigGlobals;
            }
        }
        // grab the data,
        ImageInputStream imageInputStream = null;
        try {
            // the filter passes this encoding through undecoded, so the result is the compressed data;
            // presizing it to the decoded raster size would allocate far more than it holds.
            byte[] data = imageStream.getDecodedStreamBytes(0);
            imageInputStream = ImageIO.createImageInputStream(new ByteArrayInputStream(data));
            tmpImage = decodeJbig2(decodeParams, globalsStream, imageInputStream, JBIG2_PDF_BOX);
        } catch (ClassNotFoundException | NoClassDefFoundError e) {
            // the optional library isn't reachable from the class loader that
            // loaded this class; warn once with enough detail to diagnose it.
            if (jbig2LibraryMissingLogged.compareAndSet(false, true)) {
                logger.log(Level.WARNING, "Optional Apache PDFBox JBIG2 library (" + JBIG2_PDF_BOX[0]
                        + ") was not found on the class path of " + describeClassLoader()
                        + "; JBIG2 images will not be decoded.");
                logger.log(Level.FINE, "JBIG2 library class load failure", e);
            }
        } catch (IOException | InstantiationException | InvocationTargetException | NoSuchMethodException |
                IllegalAccessException | RuntimeException e) {
            // the library is present but failed to decode this particular image; malformed data surfaces as
            // unchecked exceptions too (index out of bounds and the like), now that the read isn't reflective
            logger.log(Level.WARNING, "Error decoding JBIG2 image with the Apache PDFBox JBIG2 library.", e);
        } finally {
            // dispose the stream
            if (imageInputStream != null) {
                try {
                    imageInputStream.close();
                } catch (IOException e) {
                    logger.log(Level.WARNING, "Could not close image input stream.");
                }
            }
        }

        return finish(tmpImage, imageParams);
    }

    /**
     * The read parameters to decode with; null, the default, reads the page at full size.
     *
     * @param reader the library's reader, which makes its own kind of parameters
     */
    protected ImageReadParam readParam(ImageReader reader) {
        return null;
    }

    /**
     * Reads the page.  {@code reader} has its input and any globals set, and its page is no larger than the image
     * (see {@link #isPageSizeSane}).
     *
     * @param reader the library's reader
     * @return the page as the library reads it, at full size unless {@link #readParam} asks otherwise
     */
    protected BufferedImage read(ImageReader reader) throws IOException {
        return reader.read(0, readParam(reader));
    }

    /**
     * Whether a page {@code pageWidth} x {@code pageHeight} may be decoded for an image {@code width} x
     * {@code height}.  The page is the image, so its size is the PDF's /Width and /Height; a few header bytes
     * can declare a far bigger one, and the library allocates its bitmap, up to 2 GB, before reading any data.
     * Twice the image either way is allowed, for producers that pad.
     */
    static boolean isPageSizeSane(long pageWidth, long pageHeight, int width, int height) {
        return pageWidth > 0 && pageHeight > 0
                && pageWidth <= 2L * Math.max(width, 1) && pageHeight <= 2L * Math.max(height, 1);
    }

    /**
     * Turns what the library read into the decoded image: for a grey image, applies the /Decode array to its
     * 1-bit samples.  {@code image} is null when the optional library is absent or decoding failed.
     */
    protected BufferedImage finish(BufferedImage image, ImageParams imageParams) {
        if (image != null && imageStream.getColourSpace() instanceof DeviceGray) {
            image = ImageUtility.applyGrayDecode(image, imageParams);
        }
        // a stencil mask's fill colour and alpha are applied by the ImageStream
        return image;
    }

    protected BufferedImage decodeJbig2(DictionaryEntries decodeParams, Stream globalsStream, ImageInputStream imageInputStream,
                                        String[] jbigClasses)
            throws ClassNotFoundException, IllegalAccessException, InstantiationException, NoSuchMethodException, InvocationTargetException, IOException {
        // jbig2 is an optional jar, so we try and load it reflectively
        Class<?> jbig2ImageReaderClass = Class.forName(jbigClasses[0]);
        Class<?> jbig2ImageReaderSpiClass = Class.forName(jbigClasses[1]);
        Class<?> jbig2GlobalsClass = Class.forName(jbigClasses[2]);
        Object jbig2ImageReaderSpi = jbig2ImageReaderSpiClass.getDeclaredConstructor().newInstance();
        Constructor<?> levigoJbig2DecoderClassConstructor =
                jbig2ImageReaderClass.getDeclaredConstructor(javax.imageio.spi.ImageReaderSpi.class);
        Object jbig2Reader = levigoJbig2DecoderClassConstructor.newInstance(jbig2ImageReaderSpi);
        // set the input
        Class[] partypes = new Class[1];
        partypes[0] = Object.class;
        Object[] arglist = new Object[1];
        arglist[0] = imageInputStream;
        Method setInput = jbig2ImageReaderClass.getMethod("setInput", partypes);
        setInput.invoke(jbig2Reader, arglist);
        ImageReader reader = (ImageReader) jbig2Reader;
        try {
            // apply decode params if any.
            if (decodeParams != null && globalsStream != null) {
                byte[] globals = globalsStream.getDecodedStreamBytes(0);
                if (globals != null && globals.length > 0) {
                    try {
                        Object globalSegments = jbig2ImageReaderClass.getMethod("processGlobals", ImageInputStream.class)
                                .invoke(jbig2Reader, ImageIO.createImageInputStream(new ByteArrayInputStream(globals)));
                        if (globalSegments != null) {
                            // pass the segment data back into the decoder.
                            jbig2ImageReaderClass.getMethod("setGlobals", jbig2GlobalsClass)
                                    .invoke(jbig2Reader, globalSegments);
                        }
                    } catch (InvocationTargetException e) {
                        // GH-709: /JBIG2Globals that aren't globals. One producer points it at the page's content
                        // stream; jbig2-imageio 3.0.4 read such bytes as nothing, 3.0.5 rejects them ("Page 1
                        // missing"). Decode without them: a page that needed them fails on its own.
                        logger.log(Level.FINE, "Ignoring unreadable JBIG2Globals " + globalsStream.getPObjectReference(),
                                e.getCause());
                    }
                }
            }
            ImageParams imageParams = imageStream.getImageParams();
            int pageWidth = reader.getWidth(0);
            int pageHeight = reader.getHeight(0);
            if (!isPageSizeSane(pageWidth & 0xFFFFFFFFL, pageHeight & 0xFFFFFFFFL,
                    imageParams.getWidth(), imageParams.getHeight())) {
                throw new IOException("JBIG2 page " + (pageWidth & 0xFFFFFFFFL) + "x" + (pageHeight & 0xFFFFFFFFL)
                        + " is far larger than its image, " + imageParams.getWidth() + "x" + imageParams.getHeight());
            }
            return read(reader);
        } finally {
            reader.dispose();
        }
    }

    /**
     * Describes the class loader that loaded this class, including its URLs when
     * it is a {@link URLClassLoader}. The reflective JBIG2 load resolves against
     * this loader, so surfacing its search path makes a missing optional jar
     * (e.g. an isolated QA capture-set class path) diagnosable at a glance.
     *
     * @return human readable description of the loader and its class path.
     */
    private static String describeClassLoader() {
        ClassLoader classLoader = JBig2Decoder.class.getClassLoader();
        if (classLoader instanceof URLClassLoader) {
            return classLoader + " " + Arrays.toString(((URLClassLoader) classLoader).getURLs());
        }
        return String.valueOf(classLoader);
    }
}
