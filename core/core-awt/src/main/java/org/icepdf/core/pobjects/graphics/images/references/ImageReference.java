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
package org.icepdf.core.pobjects.graphics.images.references;

import org.icepdf.core.events.PageImageEvent;
import org.icepdf.core.events.PageLoadingEvent;
import org.icepdf.core.events.PageLoadingListener;
import org.icepdf.core.pobjects.Name;
import org.icepdf.core.pobjects.Page;
import org.icepdf.core.pobjects.Reference;
import org.icepdf.core.pobjects.Resources;
import org.icepdf.core.pobjects.graphics.GraphicsState;
import org.icepdf.core.pobjects.graphics.images.ImageStream;
import org.icepdf.core.pobjects.graphics.images.ImageUtility;
import org.icepdf.core.pobjects.graphics.images.MaskedImage;
import org.icepdf.core.pobjects.graphics.images.ReducedDecode;
import org.icepdf.core.util.Defs;
import org.icepdf.core.util.Library;

import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.geom.NoninvertibleTransformException;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Abstract ImageReference defines the core methods used in ImageStreamReference
 * MipMappedImageReference and ScaledImageReference.  The creation of these
 * objects is handled by the ImageReferenceFactory.
 *
 * @since 5.0
 */
public abstract class ImageReference implements Callable<BufferedImage> {

    /**
     * A one-line description of an image stream for log messages - filter, size and colour space - instead of
     * its whole dictionary.
     */
    protected static String describe(ImageStream imageStream) {
        if (imageStream == null) {
            return "(no image stream)";
        }
        org.icepdf.core.pobjects.DictionaryEntries entries = imageStream.getEntries();
        return "[" + entries.get(new org.icepdf.core.pobjects.Name("Filter")) + ", "
                + entries.get(new org.icepdf.core.pobjects.Name("Width")) + "x"
                + entries.get(new org.icepdf.core.pobjects.Name("Height")) + ", "
                + entries.get(new org.icepdf.core.pobjects.Name("ColorSpace")) + "]";
    }


    /** An image occupies the unit square in user space; the CTM puts it where it is drawn. */
    private static final Rectangle2D UNIT_SQUARE = new Rectangle2D.Float(0, 0, 1, 1);
    // below this many device pixels an image is drawn whole: trimming it to the clip saves less than it costs.
    private static final double MIN_CLIPPED_BLIT_DEVICE_PIXELS = 1 << 20;

    private static final Logger logger =
            Logger.getLogger(ImageReference.class.getName());

    public static boolean useProxy;

    static {
        // decide if large images will be scaled
        useProxy = Defs.booleanProperty("org.icepdf.core.imageProxy", true);
    }

    protected FutureTask<BufferedImage> futureTask;

    protected ImageStream imageStream;
    protected GraphicsState graphicsState;
    protected Resources resources;
    protected BufferedImage image;
    protected Reference reference;
    protected Name xobjectName;

    protected int imageIndex;

    // The CTM in force at the Do that created this reference: where this particular placement of the
    // image sits on the page.  Held here rather than on the ImageStream because an image XObject is
    // shared - one instance serves every placement on every page - so a transform stored there is
    // only ever the last one set.
    protected AffineTransform placement;
    protected Page parentPage;
    /**
     * Set when the most recent {@link #createImage()} failed <em>transiently</em>
     * (out of memory / GCLocker allocation stall while another thread held a JNI
     * critical section) rather than because the image is genuinely undecodable.
     * A transient failure must not latch the reference permanently off — memory
     * may recover and a later repaint should retry the decode.
     */
    protected volatile boolean transientFailure;

    /**
     * GH-625: true when this image may be decoded at a reduced size where it is drawn small (see
     * {@link ReducedDecode#isCandidate}); such a reference decodes when first drawn, at the size
     * drawn, not eagerly in full.
     */
    protected boolean reducible;

    /**
     * Wall-clock time of the last transient (out-of-memory) decode failure.  Repaints
     * that arrive within {@link #transientRetryBackoffMs} of it skip the decode
     * entirely rather than re-running an expensive full-resolution decode on every
     * frame -- which, with the image pool cleared under pressure, would thrash the
     * heap.  Once the window passes the decode is retried, so the image reappears
     * automatically as soon as memory frees.
     */
    protected volatile long lastTransientFailureTime;

    protected static final long transientRetryBackoffMs =
            Defs.intProperty("org.icepdf.core.imageProxy.retryBackoffMs", 750);

    /**
     * Maximum time a page paint will block on a single image's decode future before
     * giving up on it <em>for this pass</em> and letting the rest of the page finish.
     * This is a safety net against a genuinely hung/deadlocked decode freezing the
     * whole capture; it is deliberately generous (15s) so a slow-but-valid decode
     * (e.g. a large JPEG2000) still blocks to completion rather than flickering in a
     * paint later.  The image is retried on a subsequent paint if the window is hit.
     */
    protected static final long decodeGetTimeoutMs =
            Defs.intProperty("org.icepdf.core.imageProxy.decodeTimeoutMs", 15000);

    protected ImageReference(ImageStream imageStream, Name xobjectName, GraphicsState graphicsState,
                             Resources resources, int imageIndex, Page parentPage) {
        this.imageStream = imageStream;
        this.xobjectName = xobjectName;
        this.graphicsState = graphicsState;
        this.resources = resources;
        this.imageIndex = imageIndex;
        this.parentPage = parentPage;
    }

    public abstract int getWidth();

    public abstract int getHeight();

    public abstract BufferedImage getImage() throws InterruptedException;

    /**
     * Submits this reference's decode ({@link #call()}) to the image executor, de-duplicating against any decode
     * already in flight for the same image so two references to one image don't both decode it.  The completed
     * image is published to the {@link ImagePool} as soon as the decode finishes (closing the window between
     * decode completion and the first {@code getImage()} call), and the in-flight marker is always cleared.
     */
    /**
     * Where this placement of the image sits, as the unit square mapped by the CTM in force at its
     * {@code Do}.
     * <p>
     * An image occupies the unit square in user space, so its bounds on the page are that square
     * transformed. Computed rather than cached: the same image drawn twice has two placements, and a
     * value remembered against the shared image stream describes only one of them.
     *
     * @return bounds in page space, or null when no placement was recorded
     */
    public Rectangle2D getNormalizedBounds() {
        if (placement == null) {
            return null;
        }
        return new Path2D.Double(UNIT_SQUARE, placement).getBounds2D();
    }

    /**
     * @param placement CTM in force at this placement's {@code Do}; kept as given, so callers pass a
     *                  snapshot rather than the live graphics state
     */
    public void setPlacement(AffineTransform placement) {
        this.placement = placement;
    }

    public AffineTransform getPlacement() {
        return placement;
    }

    protected void submitDecode() {
        final ImagePool imagePool = imageStream.getLibrary().getImagePool();
        // A pooled image is handed over through the pool only: the task publishes it and
        // completes with null, so the future (held by every reference waiting on it, painted
        // or not) never pins the decoded raster.  The pool holds it softly, which lets the
        // heap reclaim it under pressure and a later paint re-decode it.
        FutureTask<BufferedImage> mine = new FutureTask<BufferedImage>(() -> {
            BufferedImage result = call();
            if (result != null && reference != null) {
                imagePool.put(reference, result);
                return null;
            }
            return result;
        }) {
            @Override
            protected void done() {
                imagePool.removeInProgress(reference);
            }
        };
        FutureTask<BufferedImage> existing = imagePool.registerInProgress(reference, mine);
        if (existing != null) {
            // another reference is already decoding this image; wait on its result.
            futureTask = existing;
        } else {
            futureTask = mine;
            Library.executeImage(mine);
        }
    }

    public void drawImage(Graphics2D aG, int aX, int aY, int aW, int aH) throws InterruptedException {
        // an image wholly outside the clip is not decoded at all: at high zoom, or when a
        // viewer renders a tile/viewport, most of a page's images are off-screen.
        if (isOutsideClip(aG, aX, aY, aW, aH)) {
            return;
        }
        BufferedImage image = getReducedImage(aG, aX, aY, aW, aH);
        if (image == null) {
            image = getImage();
        }
        if (image instanceof MaskedImage) {
            MaskedImage masked = (MaskedImage) image;
            if (MaskedImagePainter.canPaint(aG) && !ImageUtility.isCmykInkCapturing()) {
                try {
                    MaskedImagePainter.paint(aG, masked, aX, aY, aW, aH);
                    return;
                } catch (OutOfMemoryError e) {
                    logger.warning("Out of memory painting masked image, skipping " +
                            imageStream.getPObjectReference());
                    return;
                }
            }
            // a printer or vector target, or a CMYK group capture: draw it combined, as before
            image = masked.composite();
        }
        if (image != null) {
            Object interpolation = null;
            try {
                // GH-608: a minified image is drawn from a box-filtered mip level with bilinear, as
                // Java2D point-samples on shrink and drops the thin strokes of scanned pages.
                BufferedImage drawn = image;
                if (useDownsampling() && !ImageUtility.isCmykInkCapturing()
                        && ImageDownsampler.isRasterTarget(aG)
                        && ImageDownsampler.deviceScale(aG, image, aX, aY, aW, aH) < 1) {
                    interpolation = aG.getRenderingHint(RenderingHints.KEY_INTERPOLATION);
                    if (interpolation == null) {
                        interpolation = RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR;
                    }
                    aG.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                            RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    drawn = ImageDownsampler.select(aG, image, aX, aY, aW, aH);
                }
                // Java2D sizes drawImage's destination raster to the whole
                // transformed image; at high zoom that is a page-sized raster
                // (hundreds of MB) and, across several render threads at once,
                // exhausts the heap (GCLocker allocation stalls) so the image
                // silently drops.  When the graphics carries a clip smaller than
                // the image, blit only the source sub-region that maps into that
                // clip so the raster is bounded by the visible viewport, not the
                // whole page.  Skipped while a CMYK group is being rasterised, as
                // captureCmykInk assumes the full image was drawn.
                if (!drawClippedToViewport(aG, drawn, aX, aY, aW, aH)) {
                    aG.drawImage(drawn, aX, aY, aW, aH, null);
                }
                // GH-501 step 2: if a CMYK group is being rasterised, blit this
                // image's TRUE preserved CMYK samples into the ink sink, aligned to
                // the transform just used here (no-op on the normal render path).
                ImageUtility.captureCmykInk(imageStream, aG, aX, aY, aW, aH);
            } catch (OutOfMemoryError e) {
                // Java2D sizes the destination raster to the transformed image
                // bounds, so re-scaling the source cannot shrink it (and a
                // redraw would just OOM again). Skip this image and let the rest
                // of the page render rather than aborting the whole capture.
                logger.warning("Out of memory painting image, skipping " +
                        imageStream.getPObjectReference() +
                        " (" + imageStream.getImageParams().getWidth() + "x" +
                        imageStream.getImageParams().getHeight() + ")");
                image.flush();
                this.image = null;
            } catch (Exception e) {
                logger.warning("There was a problem painting image, falling back to scaled instance " +
                        imageStream.getPObjectReference() +
                        "(" + imageStream.getImageParams().getWidth() + "x" + imageStream.getImageParams().getHeight() + ")");
                int width = image.getWidth(null);
                Image scaledImage;
                // do image scaling on larger images.  This improves the softness
                // of some images that contains black and white text.
                if (width > 1000 && width < 2000) {
                    width = 1000;
                } else if (width > 2000) {
                    width = 2000;
                }
                scaledImage = image.getScaledInstance(width, -1, Image.SCALE_SMOOTH);
                image.flush();
                // try drawing the scaled image one more time.
                aG.drawImage(scaledImage, aX, aY, aW, aH, null);
                // store the scaled image for future repaints.
                this.image = ImageUtility.createBufferedImage(scaledImage);
            } finally {
                if (interpolation != null) {
                    aG.setRenderingHint(RenderingHints.KEY_INTERPOLATION, interpolation);
                }
            }
        }
    }

    /**
     * GH-625: for an image drawn far smaller than its size, the image decoded at a reduced size
     * (see {@link ReducedDecode}): the largest one kept when it is detailed enough, else a new
     * decode, shared by the tiles the image spans.  Only for a {@link #reducible} reference, drawn on
     * a raster target, and only while the full image isn't already decoded.
     *
     * @return the reduced image to draw, or null to draw the full image
     */
    private BufferedImage getReducedImage(Graphics2D aG, int aX, int aY, int aW, int aH)
            throws InterruptedException {
        if (!reducible || reference == null || ImageUtility.isCmykInkCapturing()
                || !ImageDownsampler.isRasterTarget(aG)) {
            return null;
        }
        int width = imageStream.getWidth();
        int height = imageStream.getHeight();
        int minimum = ReducedDecode.minimumFactor(imageStream);
        int factor = Math.max(minimum, ReducedDecode.factorFor(aG, width, height, aX, aY, aW, aH));
        ImagePool pool = imageStream.getLibrary().getImagePool();
        // a full decode already pooled is drawn, unless it is one the decoder shrank (GH-709)
        if (minimum < 2 && pool.get(reference) != null) {
            return null;
        }
        if (factor < 2) {
            // drawn near full size: the full decode, through the pool's in-flight decode so the tiles
            // the image spans share one.
            if (futureTask == null && !isInTransientBackoff()) {
                submitDecode();
            }
            return null;
        }
        int needed = ReducedDecode.reduced(width, factor);
        BufferedImage kept = pool.getReduced(reference);
        if (kept != null && kept.getWidth() >= needed) {
            return kept;
        }
        if (isInTransientBackoff()) {
            return null;
        }
        FutureTask<BufferedImage> mine = reducedDecode(pool, factor);
        FutureTask<BufferedImage> running = pool.registerReducedInProgress(reference, mine);
        try {
            if (running != null) {
                // a prefetch or another tile is decoding it: use that when it is detailed enough.
                BufferedImage reduced = running.get(decodeGetTimeoutMs, TimeUnit.MILLISECONDS);
                if (reduced != null && reduced.getWidth() >= needed) {
                    return reduced;
                }
            }
            mine.run();
            return mine.get();
        } catch (ExecutionException e) {
            if (isTransientDecodeFailure(e.getCause())) {
                // skip the image for now rather than try the full decode, which is bigger still
                markTransientFailure(e.getCause());
            } else {
                logger.log(Level.WARNING, e, () -> "Reduced image decode failed, decoding in full: " +
                        imageStream.getPObjectReference());
            }
            return null;
        } catch (TimeoutException e) {
            return null;
        }
    }

    /** A reduced decode of the image by {@code factor} that pools its result and clears its in-flight entry. */
    private FutureTask<BufferedImage> reducedDecode(ImagePool pool, int factor) {
        return new FutureTask<BufferedImage>(() -> {
            BufferedImage reduced = imageStream.getReducedImage(graphicsState, resources, factor);
            pool.putReduced(reference, reduced);
            return reduced;
        }) {
            @Override
            protected void done() {
                pool.removeReducedInProgress(reference, this);
            }
        };
    }

    /**
     * GH-625: starts decoding a {@link #reducible} image on the image pool at the size this paint will
     * draw it, so a page's big images decode at once, side by side, as they did when they were
     * decoded while the page was parsed; {@link #drawImage} then waits for it.  Does nothing for an
     * image outside the clip, already decoded, already being decoded, or drawn to a printer or
     * vector target.
     *
     * @param g the graphics the page is about to be painted to, in the page's user space: the space
     *          the {@link #getPlacement placement} is in
     */
    /**
     * @return true when this image may be decoded at a reduced size (GH-625), the only case
     * {@link #prefetch(Graphics2D)} does anything for
     */
    public boolean isReducible() {
        return reducible;
    }

    public void prefetch(Graphics2D g) {
        if (!reducible || reference == null || placement == null || ImageUtility.isCmykInkCapturing()
                || !ImageDownsampler.isRasterTarget(g) || isInTransientBackoff()) {
            return;
        }
        AffineTransform device = new AffineTransform(g.getTransform());
        device.concatenate(placement);
        Shape clip = g.getClip();
        if (clip != null) {
            Rectangle2D deviceClip = g.getTransform().createTransformedShape(clip).getBounds2D();
            Rectangle2D deviceImage = device.createTransformedShape(UNIT_SQUARE).getBounds2D();
            deviceImage.setRect(deviceImage.getX() - 1, deviceImage.getY() - 1,
                    deviceImage.getWidth() + 2, deviceImage.getHeight() + 2);
            if (!deviceClip.intersects(deviceImage)) {
                return;
            }
        }
        ImagePool pool = imageStream.getLibrary().getImagePool();
        int minimum = ReducedDecode.minimumFactor(imageStream);
        if (minimum < 2 && pool.get(reference) != null) {
            return;
        }
        int width = imageStream.getWidth();
        int height = imageStream.getHeight();
        int factor = Math.max(minimum, ReducedDecode.factorFor(width, height,
                Math.hypot(device.getScaleX(), device.getShearY()), Math.hypot(device.getShearX(), device.getScaleY())));
        if (factor < 2) {
            if (futureTask == null) {
                submitDecode();
            }
            return;
        }
        BufferedImage kept = pool.getReduced(reference);
        if (kept != null && kept.getWidth() >= ReducedDecode.reduced(width, factor)) {
            return;
        }
        FutureTask<BufferedImage> mine = reducedDecode(pool, factor);
        if (pool.registerReducedInProgress(reference, mine) == null) {
            Library.executeImage(mine);
        }
    }

    /**
     * Whether minified paints of this reference go through {@link ImageDownsampler}.
     *
     * @return the global {@link ImageDownsampler#isEnabled()} setting by default
     */
    protected boolean useDownsampling() {
        return ImageDownsampler.isEnabled();
    }

    /**
     * Blits only the portion of {@code image} that maps into the graphics' current
     * clip, so Java2D's destination raster is bounded by the visible viewport rather
     * than the whole (possibly page-sized) transformed image.  The image is drawn in
     * the unit-square user space of a PDF image, where {@code getClipBounds()} rounds
     * away all sub-pixel detail; the clip is therefore inverse-mapped into the image's
     * own pixel space (which is large and precise) to pick the visible source rectangle.
     *
     * @return {@code true} if the clipped sub-region was drawn (or was fully outside
     * the clip and skipped); {@code false} if the caller should fall back to a normal
     * full-image {@code drawImage}.
     */
    /**
     * True when the image's placement, in device space, misses the graphics' clip, so
     * drawing it would paint nothing.  Conservative (bounding boxes, a pixel of slack);
     * false when there is no clip, and while a CMYK group is being rasterised, as
     * captureCmykInk expects every image of the group to be drawn.
     */
    static boolean isOutsideClip(Graphics2D aG, int aX, int aY, int aW, int aH) {
        if (ImageUtility.isCmykInkCapturing()) {
            return false;
        }
        if (aW <= 0 || aH <= 0) {
            return false;
        }
        // hitClip tests the image's device bounds against the device clip directly; getClip() would build a
        // new user-space clip shape for every image (122K tiny stencil masks on 9216.pdf).  Like the bounds
        // test it replaces, it is conservative: it never reports an image that could paint as outside.
        return !aG.hitClip(aX, aY, aW, aH);
    }

    private boolean drawClippedToViewport(Graphics2D aG, BufferedImage image,
                                          int aX, int aY, int aW, int aH) {
        // captureCmykInk assumes the whole image was drawn -> don't trim under it.
        if (ImageUtility.isCmykInkCapturing()) {
            return false;
        }
        // the raster Java2D allocates follows the image's device size; a small one costs less than working
        // out the visible sub-region (a clip shape per image, 122K stencil masks on 9216.pdf).
        AffineTransform transform = aG.getTransform();
        if (Math.abs(transform.getDeterminant()) * aW * aH < MIN_CLIPPED_BLIT_DEVICE_PIXELS) {
            return false;
        }
        Shape clip = aG.getClip();
        if (clip == null || aW <= 0 || aH <= 0) {
            return false;
        }
        final int imgW = image.getWidth();
        final int imgH = image.getHeight();
        if (imgW <= 0 || imgH <= 0) {
            return false;
        }
        // source-pixel (px,py) -> user: (aX + px*aW/imgW, aY + py*aH/imgH)
        AffineTransform imgToUser = new AffineTransform();
        imgToUser.translate(aX, aY);
        imgToUser.scale(aW / (double) imgW, aH / (double) imgH);
        final Rectangle2D srcBounds;
        try {
            srcBounds = imgToUser.createInverse().createTransformedShape(clip).getBounds2D();
        } catch (NoninvertibleTransformException e) {
            return false;
        }
        // clamp the visible source rectangle to the image, with a 1px margin so
        // edge interpolation has neighbours (the seam falls outside the clip anyway).
        int sx = Math.max(0, (int) Math.floor(srcBounds.getMinX()) - 1);
        int sy = Math.max(0, (int) Math.floor(srcBounds.getMinY()) - 1);
        int sx2 = Math.min(imgW, (int) Math.ceil(srcBounds.getMaxX()) + 1);
        int sy2 = Math.min(imgH, (int) Math.ceil(srcBounds.getMaxY()) + 1);
        int sw = sx2 - sx;
        int sh = sy2 - sy;
        if (sw <= 0 || sh <= 0) {
            // image lies entirely outside the visible clip; nothing to paint.
            return true;
        }
        if (sx == 0 && sy == 0 && sw == imgW && sh == imgH) {
            // whole image is visible; let the caller do the plain (cheaper) draw.
            return false;
        }
        // getSubimage shares the parent raster (no pixel copy); draw it in place by
        // composing the image->user map with the sub-image's pixel offset.
        BufferedImage sub = image.getSubimage(sx, sy, sw, sh);
        AffineTransform draw = new AffineTransform(imgToUser);
        draw.translate(sx, sy);
        aG.drawImage(sub, draw, null);
        return true;
    }

    /**
     * Gets the original image unaltered, bypassing any ImageReference modifications.
     *
     * @return
     */
    public BufferedImage getBaseImage() {
        return imageStream.getImage(graphicsState, resources);
    }

    /**
     * @return the graphics state the image is drawn in: its fill colour paints a stencil, and a fax mask's
     * decoder needs it
     * @since 8.1
     */
    public GraphicsState getGraphicsState() {
        return graphicsState;
    }

    /**
     * @return the image's own samples, without its masks, as {@link ImageStream#getUnmaskedImage} decodes them
     * @since 8.1
     */
    public BufferedImage getUnmaskedImage() {
        return imageStream.getUnmaskedImage(graphicsState, resources);
    }

    /**
     * Creates a scaled image to match that of the instance vars width/height.
     *
     * @return decoded/encoded BufferedImage for the respective ImageStream.
     * @throws InterruptedException interrupted has occurred.
     */
    protected BufferedImage createImage() throws InterruptedException {
        transientFailure = false;
        try {
            // block until thread comes back, but only for a bounded time so a slow or
            // stuck decode can't freeze the whole page capture (see decodeGetTimeoutMs).
            FutureTask<BufferedImage> task = futureTask;
            if (task != null) {
                image = task.get(decodeGetTimeoutMs, TimeUnit.MILLISECONDS);
                if (image == null && reference != null) {
                    // the decode published to the pool (see submitDecode).
                    image = imageStream.getLibrary().getImagePool().get(reference);
                }
                futureTask = null;
            }
            if (image == null) {
                // no proxy, a failed decode, or the pool already let it go: decode here.
                image = call();
            }
        } catch (TimeoutException e) {
            // decode still running; keep the future so we resume waiting on the SAME
            // decode next time, and flag transient so getImage() neither latches the
            // image off nor re-hammers it every frame (a short backoff applies).  This
            // paint finishes without the image; a later paint fills it in.
            transientFailure = true;
            lastTransientFailureTime = System.currentTimeMillis();
            logger.warning(() -> "Image decode timed out (" + decodeGetTimeoutMs +
                    "ms), painting page without it for now: " + imageStream.getPObjectReference());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.fine("Image loading interrupted");
            throw new InterruptedException(e.getMessage());
        } catch (ExecutionException e) {
            // decode ran on the image pool; unwrap to tell a momentary heap
            // exhaustion (GCLocker stall) from a genuinely undecodable image.
            if (isTransientDecodeFailure(e.getCause())) {
                markTransientFailure(e.getCause());
            } else {
                logger.log(Level.WARNING, "Image loading execution exception", e);
            }
        } catch (OutOfMemoryError e) {
            // non-proxy path: the decode ran inline on this thread and OOM'd.
            markTransientFailure(e);
        } catch (Exception e) {
            logger.log(Level.WARNING, "Image loading execution exception", e);
        }
        return image;
    }

    /**
     * A decode failure is transient (retryable) when it was caused by running out
     * of memory -- including the "Retried waiting for GCLocker too often" allocation
     * failure the JVM raises as an {@link OutOfMemoryError} when image ops holding a
     * JNI critical section stall the collector.  Such failures clear once other work
     * frees the heap, so the image must not be latched permanently off.
     */
    private static boolean isTransientDecodeFailure(Throwable cause) {
        return cause instanceof OutOfMemoryError;
    }

    /**
     * Flags the current decode as a transient failure and resets so the next
     * {@link #getImage()} re-decodes, rather than replaying the already-completed
     * failed future or treating the null result as a permanent "undecodable" verdict.
     */
    private void markTransientFailure(Throwable cause) {
        transientFailure = true;
        lastTransientFailureTime = System.currentTimeMillis();
        futureTask = null;
        image = null;
        logger.log(Level.WARNING, cause,
                () -> "Out of memory decoding image, backing off then retrying: " +
                        imageStream.getPObjectReference());
    }

    /**
     * True while a repaint should skip re-decoding after a recent transient (OOM)
     * failure, so rapid repaints don't re-run a full-resolution decode every frame
     * and thrash the heap.  Clears itself once {@link #transientRetryBackoffMs} has
     * elapsed, letting the image reappear automatically when memory frees.
     */
    protected boolean isInTransientBackoff() {
        return transientFailure &&
                (System.currentTimeMillis() - lastTransientFailureTime) < transientRetryBackoffMs;
    }

    public ImageStream getImageStream() {
        return imageStream;
    }

    public boolean isImage() {
        return image != null;
    }

    public Name getXobjectName() {
        return xobjectName;
    }

    protected void notifyPageImageLoadedEvent(long duration, boolean interrupted) {
        if (parentPage != null) {
            PageImageEvent pageLoadingEvent =
                    new PageImageEvent(parentPage, imageIndex,
                            parentPage.getImageCount(), duration, interrupted);
            PageLoadingListener client;
            List<PageLoadingListener> pageLoadingListeners =
                    parentPage.getPageLoadingListeners();
            for (int i = pageLoadingListeners.size() - 1; i >= 0; i--) {
                client = pageLoadingListeners.get(i);
                client.pageImageLoaded(pageLoadingEvent);
            }
        }
    }

    protected void notifyImagePageEvents(long duration) {
        // sound out image loading event.
        notifyPageImageLoadedEvent(duration, image == null);
        // check to see if we're done loading and all we were waiting on was
        // the completion of this image load.
        if (parentPage != null && imageIndex == parentPage.getImageCount() &&
                parentPage.isPageInitialized() && parentPage.isPagePainted()) {
            notifyPageLoadingEnded();
        }
    }

    protected void notifyPageLoadingEnded() {
        if (parentPage != null) {
            PageLoadingEvent pageLoadingEvent =
                    new PageLoadingEvent(parentPage, parentPage.isInitiated());
            PageLoadingListener client;
            List<PageLoadingListener> pageLoadingListeners =
                    parentPage.getPageLoadingListeners();
            for (int i = pageLoadingListeners.size() - 1; i >= 0; i--) {
                client = pageLoadingListeners.get(i);
                client.pageLoadingEnded(pageLoadingEvent);
            }
        }
    }
}
