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
package org.icepdf.core.pobjects;

import org.icepdf.core.SecurityCallback;
import org.icepdf.core.application.ProductInfo;
import org.icepdf.core.exceptions.PDFSecurityException;
import org.icepdf.core.io.source.HttpRangeFetcher;
import org.icepdf.core.io.source.RangeCache;
import org.icepdf.core.io.source.RangeFetchException;
import org.icepdf.core.io.source.RangeFetcher;
import org.icepdf.core.io.source.ThrottledLink;
import org.icepdf.core.pobjects.acroform.FieldDictionary;
import org.icepdf.core.pobjects.acroform.InteractiveForm;
import org.icepdf.core.pobjects.annotations.AbstractWidgetAnnotation;
import org.icepdf.core.pobjects.annotations.RedactionAnnotation;
import org.icepdf.core.pobjects.graphics.WatermarkCallback;
import org.icepdf.core.pobjects.graphics.images.ImageUtility;
import org.icepdf.core.pobjects.graphics.text.PageText;
import org.icepdf.core.pobjects.security.SecurityManager;
import org.icepdf.core.pobjects.structure.CrossReferenceRoot;
import org.icepdf.core.pobjects.structure.Header;
import org.icepdf.core.pobjects.structure.Trailer;
import org.icepdf.core.util.Defs;
import org.icepdf.core.util.Library;
import org.icepdf.core.util.redaction.RedactionReport;
import org.icepdf.core.util.redaction.RedactionRequest;
import org.icepdf.core.util.updater.DocumentBuilder;
import org.icepdf.core.util.updater.WriteMode;
import org.icepdf.core.util.updater.modifiers.ModifierFactory;
import org.icepdf.core.util.updater.modifiers.PageRemovalModifier;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.URLConnection;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * <p>The <code>Document</code> class represents a PDF document and provides
 * access to the hierarchy of objects contained in the body section of the
 * PDF document.  Most of the objects in the hierarchy are dictionaries which
 * contain references to page content and other objects such such as annotations.
 * For more information on the document object hierarchy, see the <i>icepdf
 * Developer's Guide</i>.</p>
 * <br>
 * <p>The <code>Document</code> class also provides access to methods responsible
 * for rendering PDF document content.  Methods are available to capture page
 * content to a graphics context or extract image and text data on a page-by-page
 * basis.</p>
 * <br>
 * <p>If your PDF rendering application will be accessing encrypted documents,
 * it is important to implement the SecurityCallback.  This interface provides
 * methods for getting password data from a user if needed.<p>
 *
 * @since 1.0
 */
public class Document {

    // bytes a range source fetches from the end of the file on opening: Trailer looks up to 32000 back for startxref
    private static final int TAIL_FETCH = 64 * 1024;

    private static final Logger logger =
            Logger.getLogger(Document.class.getName());

    /**
     * Gets the version number of icepdf rendering core.  This is not the version
     * number of the PDF format used to encode this document.
     *
     * @return version number of icepdf's rendering core.
     */
    public static String getLibraryVersion() {
        return ProductInfo.VERSION +
                (ProductInfo.RELEASE_TYPE != null && !ProductInfo.RELEASE_TYPE.isEmpty() ?
                        "-" + ProductInfo.RELEASE_TYPE : "");
    }

    // optional watermark callback
    private WatermarkCallback watermarkCallback;

    // core catalog, root of the document hierarchy.
    private Catalog catalog;

    // state manager for tracking object that have been touched in some way
    // for editing purposes,
    private StateManager stateManager;

    // This is the original file or url path of where the PDF document was load
    // from
    private String origin;

    // This is the location of the file when it is saved to the hard drive.  This
    // is usually only different from the origin if the the PDF document
    // was loaded from a URL
    private String cachedFilePath;

    // callback for password dialogs, or command line access.
    private SecurityCallback securityCallback;

    // disable/enable file caching when downloading url data streams
    private static boolean isCachingEnabled;

    /**
     * {@link #setFile} maps a file of at least {@link #MAP_FILE_THRESHOLD_PROPERTY} MB read-only into
     * memory instead of copying it onto the heap, so a 300MB document doesn't hold 300MB of heap for
     * as long as it is open.  On by default; the threshold defaults to 64MB or a sixteenth of the
     * maximum heap, whichever is smaller, and a file that can't be mapped is copied.  Caveats: the mapping
     * is released only when the buffer is garbage collected, so on Windows the file can't be
     * replaced or deleted while it lingers (the GH-323 problem); and the file must not be truncated
     * or overwritten in place while open - write a save to a temporary file and move it over the
     * original, as both viewers do, never a {@code FileOutputStream} on the open file itself.  Another
     * program truncating the file while it is open makes reads fail with an {@link InternalError}
     * rather than an {@link IOException}.
     */
    public static final String MAP_FILE_PROPERTY = "org.icepdf.core.document.mapFile";
    public static final String MAP_FILE_THRESHOLD_PROPERTY = "org.icepdf.core.document.mapFileThreshold";
    private boolean fileMapped;

    private final Library library;

    private FileChannel documentFileChannel;
    private RandomAccessFile randomAccessFile;
    private ByteBuffer documentByteBuffer;
    // the remote bytes of a document opened over HTTP range requests (GH-662)
    private RangeCache rangeCache;
    private CrossReferenceRoot crossReferenceRoot;

    // what the next write should redact, and what the last one did
    private RedactionRequest redactionRequest;
    private RedactionReport redactionReport;

    static {
        // sets if file caching is enabled or disabled.
        isCachingEnabled =
                Defs.sysPropertyBoolean("org.icepdf.core.streamcache.enabled",
                        true);
    }

    /**
     * Creates a new instance of a Document.  A Document class represents
     * one PDF document.
     */
    public Document() {
        library = new Library();
    }

    /**
     * Sets a page watermark implementation to be painted on top of the page
     * content.  Watermark can be specified for each page or once by calling
     * document.setWatermark().
     *
     * @param watermarkCallback watermark implementation.
     */
    public void setWatermarkCallback(WatermarkCallback watermarkCallback) {
        this.watermarkCallback = watermarkCallback;
    }

    /**
     * Utility method for setting the origin (filepath or URL) of this Document
     *
     * @param o new origin value
     *          {@link #getDocumentOrigin}
     */
    private void setDocumentOrigin(String o) {
        origin = o;
        if (logger.isLoggable(Level.FINE)) {
            logger.config(
                    "MEMFREE: " + Runtime.getRuntime().freeMemory() + " of " +
                            Runtime.getRuntime().totalMemory());
            logger.config("LOADING: " + o);
        }
    }

    /**
     * Sets the cached file path in the case of opening a file from a URL.
     *
     * @param o new cached file path value
     *          {@link #getDocumentCachedFilePath}
     */
    private void setDocumentCachedFilePath(String o) {
        cachedFilePath = o;
    }

    /**
     * Returns the cached file path in the case of opening a file from a URL.
     *
     * @return file path
     */
    private String getDocumentCachedFilePath() {
        return cachedFilePath;
    }

    /**
     * A failure to open the document, which the caller also gets as the exception.  A security
     * exception is the expected outcome of a missing, wrong or cancelled password, so it is logged
     * quietly; anything else is an error worth logging loudly.
     */
    private static void logLoadFailure(String message, Exception e) {
        logger.log(e instanceof PDFSecurityException ? Level.FINE : Level.SEVERE, message, e);
    }

    /**
     * Load a PDF file from the given path and initiates the document's Catalog.
     *
     * @param filepath path of PDF document.
     * @throws PDFSecurityException if a security provider cannot be found
     *                              or there is an error decrypting the file.
     * @throws IOException          if a problem setting up, or parsing the file.
     */
    public void setFile(String filepath)
            throws PDFSecurityException, IOException {
        setDocumentOrigin(filepath);

        File file = new File(filepath);
        try {
            setInputStream(mapOrCopyFile(file));
        } catch (Exception e) {
            logLoadFailure("Failed to set document file path", e);
            throw e;
        }
    }

    /** The file mapped read-only when {@link #MAP_FILE_PROPERTY} is on and it is big enough, else copied. */
    private ByteBuffer mapOrCopyFile(File file) throws IOException {
        long size = file.length();
        long threshold = (long) Defs.intProperty(MAP_FILE_THRESHOLD_PROPERTY, defaultMapThresholdMb()) << 20;
        if (!Defs.booleanProperty(MAP_FILE_PROPERTY, true) || size < threshold || size > Integer.MAX_VALUE) {
            return copyFileToByteBuffer(file);
        }
        RandomAccessFile mapped = new RandomAccessFile(file, "r");
        try {
            FileChannel channel = mapped.getChannel();
            ByteBuffer buffer = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size());
            randomAccessFile = mapped;
            documentFileChannel = channel;
            fileMapped = true;
            return buffer;
        } catch (IOException | RuntimeException e) {
            logger.log(Level.FINE, "Could not map the file, copying it: ", e);
            mapped.close();
            return copyFileToByteBuffer(file);
        }
    }

    /** 64MB, or a sixteenth of the maximum heap on a smaller one. */
    static int defaultMapThresholdMb() {
        return (int) Math.max(1, Math.min(64, Runtime.getRuntime().maxMemory() / 16 >> 20));
    }

    /**
     * @return true if the document's bytes are a read-only mapping of its file rather than a copy on
     * the heap (see {@link #MAP_FILE_PROPERTY})
     */
    public boolean isFileMapped() {
        return fileMapped;
    }

    private ByteBuffer copyFileToByteBuffer(File file) throws IOException {
        randomAccessFile = new RandomAccessFile(file, "r");
        documentFileChannel = randomAccessFile.getChannel();
        long fileSize = documentFileChannel.size();
        ByteBuffer buffer = ByteBuffer.allocate((int) fileSize);
        documentFileChannel.read(buffer);
        buffer.flip();
        return buffer;
    }

    /**
     * Load a PDF file from the given URL and initiates the document's Catalog.  The whole document is
     * downloaded before this returns, through the URL's {@link URLConnection}, as in 8.0: whatever the JVM has
     * set for every connection applies, such as the default {@link java.net.Authenticator}, cookie handler,
     * proxy selector, {@code HttpsURLConnection} socket factory and hostname verifier, and registered URL
     * stream handlers.
     * <p>
     * The connection's own defaults apply too, and they're not hardened: there's no connect or read timeout
     * unless the JVM sets one ({@code sun.net.client.defaultConnectTimeout}, {@code
     * sun.net.client.defaultReadTimeout}), redirects are followed as {@code HttpURLConnection} follows them,
     * and the body is read to its end however big it is.  For a URL that comes from a user or another
     * document, or to open a large remote document a page at a time, use {@link #setUrl(URL, UrlLoadOptions)},
     * which bounds the body, times out, and drops the caller's headers on a redirect to another origin.
     * <p>
     * If the system property org.icepdf.core.streamcache.enabled=true, the file
     * will be cached to a temp file; otherwise, the complete document stream will
     * be stored in memory.
     *
     * @param url location of file.
     * @throws PDFSecurityException if a security provider can not be found
     *                              or there is an error decrypting the file.
     * @throws IOException          if a problem downloading, setting up, or parsing the file.
     */
    public void setUrl(URL url)
            throws PDFSecurityException, IOException {
        setUrlByConnection(url);
    }

    /**
     * Reads a URL whole through its {@link URLConnection}: any URL for {@link #setUrl(URL)}, and one that isn't
     * {@code http} or {@code https} ({@code file:}, {@code jar:} and so on) for {@link #setUrl(URL, UrlLoadOptions)}.
     */
    private void setUrlByConnection(URL url) throws PDFSecurityException, IOException {
        try (InputStream in = url.openConnection().getInputStream()) {
            setInputStream(in, url.toString());
        }
    }

    private static boolean isHttp(URL url) {
        String scheme = url.getProtocol().toLowerCase(Locale.ROOT);
        return scheme.equals("http") || scheme.equals("https");
    }

    /**
     * Load a PDF file from the given URL, as {@link UrlLoadOptions} says (GH-662).  With range requests on, an
     * {@code http} or {@code https} document is fetched as it's read rather than downloaded first: opening it
     * fetches the start and end of the file, and each page then fetches the objects it draws.  Saving and
     * signature validation fetch whatever is left.  A server that can't serve byte ranges sends the whole
     * document, which is then opened whole.  Any other scheme is read through its {@link URLConnection}.
     *
     * @param url     location of the document
     * @param options how to fetch it
     * @throws PDFSecurityException if a security provider can not be found
     *                              or there is an error decrypting the file.
     * @throws IOException          if a problem downloading, setting up, or parsing the file.
     * @since 8.1
     */
    public void setUrl(URL url, UrlLoadOptions options)
            throws PDFSecurityException, IOException {
        if (!isHttp(url)) {
            setUrlByConnection(url);
            return;
        }
        HttpClient client = options.getHttpClient();
        if (client == null) {
            // redirects are followed by HttpRangeFetcher, which drops the caller's headers on leaving their origin
            HttpClient.Builder builder = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER);
            if (options.getConnectTimeout() != null) {
                builder.connectTimeout(options.getConnectTimeout());
            }
            client = builder.build();
        }
        URI uri;
        try {
            uri = url.toURI();
        } catch (URISyntaxException e) {
            throw new IOException("Not a valid URI: " + url, e);
        }
        ThrottledLink link = options.getThrottle() != null ? new ThrottledLink(options.getThrottle()) : null;
        if (!options.isRangeRequests()) {
            byte[] whole = HttpRangeFetcher.fetchAll(client, uri, options.getHeaders(), options.getRequestTimeout());
            if (link != null) {
                link.transfer(whole.length);
            }
            setByteArray(whole, 0, whole.length, url.toString());
            return;
        }
        long sent = System.nanoTime();
        // the end of the file is read next (startxref, the trailer, the cross-reference, see setRangeCache): ask
        // for it now too, rather than once the first chunk is in
        CompletableFuture<TailFetch> tail = fetchTail(client, uri, options, link);
        HttpRangeFetcher.Opened opened = HttpRangeFetcher.open(client, uri, options.getHeaders(),
                options.getRequestTimeout(), options.getChunkSize());
        if (opened.getWholeDocument() != null) {
            tail.cancel(false);
            byte[] whole = opened.getWholeDocument();
            if (link != null) {
                link.transfer(whole.length);
            }
            setByteArray(whole, 0, whole.length, url.toString());
            return;
        }
        if (link != null) {
            link.transfer(opened.getFirstChunk().length);
        }
        RangeFetcher fetcher = link != null ? link.wrap(opened.getFetcher()) : opened.getFetcher();
        RangeCache cache = new RangeCache(fetcher, options.getChunkSize(), options.getBlockSize(),
                options.getProbeSize(), options.getMaxConcurrentRequests());
        cache.seed(opened.getFirstChunk(), sent, System.nanoTime(), 206);
        TailFetch fetched = joinTail(tail);
        if (fetched != null && !cache.isComplete() && fetched.tail.getTotal() == cache.length()) {
            cache.seed(fetched.tail.getFrom(), fetched.tail.getBytes(), fetched.startNanos, fetched.endNanos, 206);
        }
        setRangeCache(cache, url.toString());
    }

    /** A tail fetched by {@link #fetchTail}, and when. */
    private static final class TailFetch {
        final HttpRangeFetcher.Tail tail;
        final long startNanos;
        final long endNanos;

        TailFetch(HttpRangeFetcher.Tail tail, long startNanos, long endNanos) {
            this.tail = tail;
            this.startNanos = startNanos;
            this.endNanos = endNanos;
        }
    }

    /**
     * Sends {@link HttpRangeFetcher#fetchTail} on a thread of its own, to be answered while the first chunk is.
     */
    private static CompletableFuture<TailFetch> fetchTail(HttpClient client, URI uri, UrlLoadOptions options,
                                                          ThrottledLink link) {
        return CompletableFuture.supplyAsync(() -> {
            long start = System.nanoTime();
            // a block more than setRangeCache reads, so the block its range starts in is whole too
            HttpRangeFetcher.Tail tail = HttpRangeFetcher.fetchTail(client, uri, options.getHeaders(),
                    options.getRequestTimeout(), TAIL_FETCH + options.getBlockSize());
            if (tail == null) {
                return null;
            }
            if (link != null) {
                link.transfer(tail.getBytes().length);
            }
            return new TailFetch(tail, start, System.nanoTime());
        }, task -> {
            Thread thread = new Thread(task, "icepdf-url-tail");
            thread.setDaemon(true);
            thread.start();
        });
    }

    /**
     * @return the tail, or null when it failed: it's only a head start, the parser fetches what it needs anyway
     */
    private static TailFetch joinTail(CompletableFuture<TailFetch> tail) {
        try {
            // join() doesn't heed interrupts: like every network wait here, see Uninterruptibly
            return tail.join();
        } catch (CompletionException | CancellationException e) {
            logger.log(Level.FINE, "Tail of the document not fetched ahead", e);
            return null;
        }
    }

    /**
     * @return false while a document opened with {@link #setUrl(URL, UrlLoadOptions)} still has bytes to
     * fetch; true for any other document, which is read whole before it opens
     * @since 8.1
     */
    public boolean isFullyLoaded() {
        RangeCache cache = rangeCache;
        return cache == null || cache.isComplete();
    }

    /**
     * @return the bytes of the document read so far: all of them, unless it's still being fetched
     * ({@link #isFullyLoaded()})
     * @since 8.1
     */
    public long getBytesLoaded() {
        RangeCache cache = rangeCache;
        if (cache != null) {
            return cache.isComplete() ? cache.length() : Math.min(cache.getBytesFetched(), cache.length());
        }
        return getDocumentLength();
    }

    /**
     * @return what fetching this document has cost so far, for a network panel or a log: requests, retries,
     * which parts of the file have arrived. Null for a document not fetched in ranges (a local file, or one a
     * server sent whole).
     * @since 8.1
     */
    public FetchStats getFetchStats() {
        RangeCache cache = rangeCache;
        return cache != null ? cache.stats() : null;
    }

    /**
     * @return the document's length in bytes, or 0 when no document is open
     * @since 8.1
     */
    public long getDocumentLength() {
        RangeCache cache = rangeCache;
        if (cache != null) {
            return cache.length();
        }
        ByteBuffer buffer = library.getDocumentSource().getBuffer();
        return buffer != null ? buffer.capacity() : 0;
    }

    /**
     * Opens a document from a range source; package private so tests can supply their own (GH-662).
     */
    void setRangeCache(RangeCache cache, String pathOrURL) throws PDFSecurityException, IOException {
        setDocumentOrigin(pathOrURL);
        rangeCache = cache;
        try {
            // the header, and the end of the file: startxref and, usually, the cross-reference itself
            cache.ensure(0, 8 * 1024, FetchStats.Initiator.OPEN);
            cache.ensure(cache.length() - TAIL_FETCH, TAIL_FETCH, FetchStats.Initiator.OPEN);
            documentByteBuffer = cache.getBuffer();
            setInputStream(documentByteBuffer);
        } catch (Exception e) {
            logLoadFailure("Failed to open the document from " + pathOrURL, e);
            // a caller whose setUrl threw won't dispose the document: let go of the temp file and its channel
            if (rangeCache == cache) {
                rangeCache = null;
                cache.close();
            }
            throw e;
        }
    }

    /**
     * Load a PDF file from the given input stream and initiates the document's Catalog.
     * If the system property org.icepdf.core.streamcache.enabled=true, the file
     * will be cached to a temp file; otherwise, the complete document stream will
     * be stored in memory.
     *
     * @param inputStream input stream containing PDF data
     * @param pathOrURL   value assigned to document origin
     * @throws PDFSecurityException if a security provider can not be found
     *                              or there is an error decrypting the file.
     * @throws IOException          if a problem setting up, or parsing the SeekableInput.
     */
    public void setInputStream(InputStream inputStream, String pathOrURL)
            throws PDFSecurityException, IOException {
        setDocumentOrigin(pathOrURL);

        if (!isCachingEnabled) {
            documentByteBuffer = ByteBuffer.wrap(inputStream.readAllBytes());
            setInputStream(documentByteBuffer);
        }
        // if caching is allowed cache the url to file
        else {
            // create tmp file and write bytes to it.
            File tempFile = File.createTempFile(
                    "ICEpdfTempFile" + getClass().hashCode(),
                    ".tmp");
            // Delete temp file on exit
            tempFile.deleteOnExit();

            Files.copy(inputStream, tempFile.toPath(), StandardCopyOption.REPLACE_EXISTING);

            setDocumentCachedFilePath(tempFile.getAbsolutePath());

            try {
                setInputStream(copyFileToByteBuffer(tempFile));
            } catch (Exception e) {
                logLoadFailure("Failed to set document input stream", e);
                throw e;
            }
        }
    }

    /**
     * Load a PDF file from the given byte array and initiates the document's Catalog.
     * If the system propertyorg.icepdf.core.streamcache.enabled=true, the file
     * will be cached to a temp file; otherwise, the complete document stream will
     * be stored in memory.
     * The given byte array is not necessarily copied, and will try to be directly
     * used, so do not modify it after passing it to this method.
     *
     * @param data      byte array containing PDF data
     * @param offset    the index into the byte array where the PDF data begins
     * @param length    the number of bytes in the byte array belonging to the PDF data
     * @param pathOrURL value assigned to document origin
     * @throws PDFSecurityException if a security provider can not be found
     *                              or there is an error decrypting the file.
     * @throws IOException          if a problem setting up, or parsing the SeekableInput.
     */
    public void setByteArray(byte[] data, int offset, int length, String pathOrURL)
            throws PDFSecurityException, IOException {   // security, state, io?
        setDocumentOrigin(pathOrURL);

        if (!isCachingEnabled) {
            documentByteBuffer = ByteBuffer.wrap(data, offset, length);
            setInputStream(documentByteBuffer);
        }
        // if caching is allowed cache the url to file
        else {
            // create tmp file and write bytes to it.
            File tempFile = File.createTempFile(
                    "ICEpdfTempFile" + getClass().hashCode(),
                    ".tmp");
            // Delete temp file on exit
            tempFile.deleteOnExit();

            // Write the data to the temp file.
            try {
                Files.copy(new ByteArrayInputStream(data), tempFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                logger.log(Level.FINE, "Error writing PDF output stream.", e);
                throw e;
            }

            setDocumentCachedFilePath(tempFile.getAbsolutePath());

            try {
                setInputStream(copyFileToByteBuffer(tempFile));
            } catch (Exception e) {
                logLoadFailure("Failed to set document input stream", e);
                throw e;
            }
        }
    }

    /**
     * Sets the input stream of the PDF file to be rendered.
     *
     * @param input ByteBuffer containing PDF data stream
     * @throws PDFSecurityException security error
     * @throws IOException          io error during stream handling
     */
    private void setInputStream(ByteBuffer input)
            throws PDFSecurityException, IOException, IllegalStateException {
        try {
            // load the head
            // repository of all PDF object associated with this document.
            Header header = new Header();
            int capacity = input.capacity();
            input = header.parseHeader(input);

            library.getDocumentSource().setBuffer(input);
            if (rangeCache != null) {
                // the header may have sliced off junk before %PDF; offsets are the slice's
                library.getDocumentSource().setRangeCache(rangeCache, capacity - input.capacity());
            }
            library.setFileHeader(header);

            // create instance of CrossReferenceRoot as we may need it the trailer can't be correctly decoded.
            crossReferenceRoot = new CrossReferenceRoot(library);
            // header created
            Trailer trailer = new Trailer();
            try {
                trailer.parseXrefOffset(input);
            } catch (Exception e) {
                trailer.setLazyInitializationFailed(true);
                logger.log(Level.WARNING, "Trailer loading failed, reindexing file.", e);
            }

            if (!trailer.isLazyInitializationFailed()) {
                try {
                    crossReferenceRoot.setTrailer(trailer);
                    crossReferenceRoot.initialize(input);
                    library.setCrossReferenceRoot(crossReferenceRoot);
                } catch (Exception e) {
                    // bytes that didn't arrive aren't a damaged file: rebuilding would fetch the whole document,
                    // so the open fails instead (GH-662)
                    RangeFetchException fetchFailure = rangeFetchFailure(e);
                    if (fetchFailure != null) {
                        throw fetchFailure;
                    }
                    crossReferenceRoot.setInitializationFailed(true);
                    logger.log(Level.WARNING, "Cross reference loading failed, reindexing file.", e);
                }
            }

            // linear traversal of file.
            if (trailer.isLazyInitializationFailed() || crossReferenceRoot.isInitializationFailed()) {
                crossReferenceRoot = library.rebuildCrossReferenceTable();
                library.setCrossReferenceRoot(crossReferenceRoot);
            }

            PTrailer trailerDictionary = crossReferenceRoot.getTrailerDictionary();
            if (trailerDictionary == null) {
                throw new IOException(notAPdfMessage(header, "no trailer found"));
            }

            // finalized security
            boolean madeSecurityManager = library.makeSecurityManager(trailerDictionary);
            if (madeSecurityManager) {
                library.attemptAuthorizeSecurityManager(this, securityCallback);
            }
            // set up a signature permission dictionary
            library.configurePermissions();
            // a rebuilt index of an encrypted file could not read its object streams until now
            library.indexDeferredObjectStreams();

            catalog = trailerDictionary.getRootCatalog();
            if (catalog == null) {
                throw new IOException(notAPdfMessage(header, "no document catalog found"));
            }
            catalog.init();
            library.setCatalog(catalog);

            // create new instance of state manager and add it to the library
            stateManager = new StateManager(crossReferenceRoot);
            library.setStateManager(stateManager);
        } catch (PDFSecurityException | IOException e) {
            dispose();
            logLoadFailure("Failed to load PDF Document.", e);
            throw e;
        } catch (Exception e) {
            dispose();
            logger.log(Level.SEVERE, "Error loading PDF Document.", e);
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** The {@link RangeFetchException} behind {@code e}, if a range fetch is what failed. */
    private static RangeFetchException rangeFetchFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof RangeFetchException) {
                return (RangeFetchException) t;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
    }

    /**
     * Message for input that has no usable PDF structure, so a caller can tell "this isn't a PDF" from a
     * damaged PDF that loaded or from an internal error.
     */
    private static String notAPdfMessage(Header header, String reason) {
        return header.isVersionMarkerFound()
                ? "Not a readable PDF: " + reason + "."
                : "Not a PDF: no %PDF- header and " + reason + ".";
    }

    /**
     * Gets the page dimension of the indicated page number using the specified
     * rotation factor.
     *
     * @param pageNumber   Page number for the given dimension.  The page
     *                     number is zero-based.
     * @param userRotation Rotation, in degrees, that has been applied to page
     *                     when calculating the dimension.
     * @return page dimension for the specified page number
     * {@link #getPageDimension(int, float, float)}
     */
    public PDimension getPageDimension(int pageNumber, float userRotation) {
        Page page = catalog.getPageTree().getPage(pageNumber);
        return page.getSize(userRotation);
    }

    /**
     * Gets the page dimension of the indicated page number using the specified
     * rotation and zoom settings.  If the page does not exist then a zero
     * dimension is returned.
     *
     * @param pageNumber   Page number for the given dimension.  The page
     *                     number is zero-based.
     * @param userRotation Rotation, in degrees, that has been applied to page
     *                     when calculating the dimension.
     * @param userZoom     Any deviation from the page's actual size, by zooming in or out.
     * @return page dimension for the specified page number.
     * {@link #getPageDimension(int, float)}
     */
    public PDimension getPageDimension(int pageNumber, float userRotation, float userZoom) {
        Page page = catalog.getPageTree().getPage(pageNumber);
        if (page != null) {
            return page.getSize(userRotation, userZoom);
        } else {
            return new PDimension(0, 0);
        }
    }

    /**
     * Returns the origin (filepath or URL) of this Document.  This is the original
     * location of the file where the method getDocumentLocation returns the actual
     * location of the file.  The origin and location of the document will only
     * be different if it was loaded from a URL or an input stream.
     *
     * @return file path or URL
     * {@link #getDocumentLocation}
     */
    public String getDocumentOrigin() {
        return origin;
    }

    /**
     * Returns the file location or URL of this Document. This location may be different
     * from the file origin if the document was loaded from a URL or input stream.
     * If the file was loaded from a URL or input stream the file location is
     * the path to where the document content is cached.
     *
     * @return file path
     * {@link #getDocumentOrigin()}
     */
    public String getDocumentLocation() {
        if (cachedFilePath != null)
            return cachedFilePath;
        return origin;
    }

    /**
     * Gets an instance of the the document state manager which stores references
     * of object that need to be written to file.
     *
     * @return stateManager instance for this document.
     */
    public StateManager getStateManager() {
        return stateManager;
    }

    /**
     * Returns the total number of pages in this document.
     *
     * @return number of pages in the document
     */
    public int getNumberOfPages() {
        try {
            return catalog.getPageTree().getNumberOfPages();
        } catch (Exception e) {
            logger.log(Level.FINE, "Error getting number of pages.", e);
            throw e;
        }
    }

    /**
     * Paints the contents of the given page number to the graphics context using
     * the specified rotation, zoom, rendering hints and page boundary.
     *
     * @param pageNumber     Page number to paint.  The page number is zero-based.
     * @param g              graphics context to which the page content will be painted.
     * @param renderHintType Constant specified by the GraphicsRenderingHints class.
     *                       There are two possible entries, SCREEN and PRINT, each with configurable
     *                       rendering hints settings.
     * @param pageBoundary   Constant specifying the page boundary to use when
     *                       painting the page content.
     * @param userRotation   Rotation factor, in degrees, to be applied to the rendered page.
     * @param userZoom       Zoom factor to be applied to the rendered page.
     * @throws InterruptedException thread interrupted.
     */
    public void paintPage(int pageNumber, Graphics g, final int renderHintType,
                          final int pageBoundary, float userRotation, float userZoom) throws InterruptedException {
        Page page = catalog.getPageTree().getPage(pageNumber);
        page.init();
        PDimension sz = page.getSize(userRotation, userZoom);
        int pageWidth = (int) sz.getWidth();
        int pageHeight = (int) sz.getHeight();

        Graphics gg = g.create(0, 0, pageWidth, pageHeight);
        page.paint(gg, renderHintType, pageBoundary, userRotation, userZoom);

        gg.dispose();
    }

    /**
     * Dispose of Document, freeing up all used resources.
     */
    public void dispose() {
        // clean up file it will clean up any file channels and file descriptors too
        if (randomAccessFile != null) {
            try {
                randomAccessFile.close();
            } catch (IOException e) {
                logger.log(Level.FINE, "Error closing document random access file.", e);
            }
            randomAccessFile = null;
            documentFileChannel = null;
        }

        if (documentByteBuffer != null) {
            documentByteBuffer.clear();
        }
        if (fileMapped) {
            // the mapping goes only when its buffer is collected, and until then Windows won't let
            // the file be replaced: let go of it, leaving an empty buffer for any late reader.
            synchronized (library.getDocumentSource().getLock()) {
                library.getDocumentSource().setBuffer(ByteBuffer.allocate(0));
            }
        }

        if (rangeCache != null) {
            synchronized (library.getDocumentSource().getLock()) {
                library.getDocumentSource().setRangeCache(null, 0);
                library.getDocumentSource().setBuffer(ByteBuffer.allocate(0));
            }
            rangeCache.close();
            rangeCache = null;
            documentByteBuffer = null;
        }

        String fileToDelete = getDocumentCachedFilePath();
        if (fileToDelete != null) {
            File file = new File(fileToDelete);
            boolean success = file.delete();
            if (!success) {
                logger.log(Level.WARNING, () -> "Error deleting URL cached to file " + fileToDelete);
            }
        }
    }

    /**
     * Takes the internal PDF data, which may be in a file or in RAM,
     * and write it to the provided OutputStream.
     * The OutputStream is not flushed or closed, in case this method's
     * caller requires otherwise.
     *
     * @param out OutputStream to which the PDF file bytes are written.
     * @return The length of the PDF file copied
     * @throws IOException if there is some problem reading or writing the PDF data
     */
    public long writeToOutputStream(OutputStream out) throws IOException, InterruptedException {
        return writeToOutputStream(out, WriteMode.INCREMENT_UPDATE);
    }

    /**
     * Takes the internal PDF data, which may be in a file or in RAM,
     * and write it to the provided OutputStream.
     * The OutputStream is not flushed or closed, in case this method's
     * caller requires otherwise.
     *
     * @param out       OutputStream to which the PDF file bytes are written.
     * @param writeMode write mode used to update the file with changes.  Redactions are only burned
     *                  by {@link WriteMode#FULL_UPDATE}; an incremental update can only append, so it
     *                  cannot remove redacted content.  Saving incrementally with redactions pending
     *                  logs a warning and leaves the redaction annotations unburned.
     * @return The length of the PDF file copied
     * @throws IOException if there is some problem reading or writing the PDF data
     */
    public long writeToOutputStream(OutputStream out, WriteMode writeMode) throws IOException, InterruptedException {
        warnIfRedactionsPending(writeMode);
        // saving copies every byte: a range source fetches what it hasn't yet (GH-662)
        library.getDocumentSource().ensureAll();
        if (documentFileChannel != null) {
            synchronized (library.getDocumentSource().getLock()) {
                ByteBuffer documentByteBuffer = library.getDocumentSource().getBuffer();
                documentByteBuffer.position(0);
                int documentLength = documentByteBuffer.remaining();
                long newDocumentLength = new DocumentBuilder().createDocument(
                        writeMode,
                        this,
                        library.getDocumentSource().getBuffer(),
                        out,
                        documentLength);
                return newDocumentLength;
            }
        } else if (documentByteBuffer != null) {
            synchronized (library.getDocumentSource().getLock()) {
                documentByteBuffer.position(0);
                int documentLength = documentByteBuffer.remaining();
                long newDocumentLength = new DocumentBuilder().createDocument(
                        writeMode,
                        this,
                        library.getDocumentSource().getBuffer(),
                        out,
                        documentLength);
                return newDocumentLength;
            }
        } else {
            return 0;
        }
    }

    /**
     * Redactions are burned into the content streams by the full updater; by its nature an
     * incremental update can only append, so it cannot remove the content being redacted.  Saving
     * incrementally with redaction annotations still pending is a legitimate operation - the
     * annotations are unburned markup, and the document is saved as work in progress - so this is a
     * warning rather than an error, and the caller's chosen write mode is honoured.  Promoting the
     * write to a full update would rewrite and renumber every object, invalidating any existing
     * signature the incremental path would have preserved.
     *
     * @param writeMode write mode requested by the caller, which is honoured either way
     */
    private void warnIfRedactionsPending(WriteMode writeMode) {
        if (writeMode == WriteMode.INCREMENT_UPDATE && stateManager != null
                && stateManager.hasRedactions()) {
            logger.warning("Saving incrementally with redaction annotations still pending; the " +
                    "redacted content is NOT removed by an incremental update.  Write with " +
                    "WriteMode.FULL_UPDATE to burn the redactions.");
        }
    }

    /**
     * Copies the pre-existing PDF file, and appends an incremental update for
     * any edits, to the specified OutputStream.
     *
     * @param out OutputStream to which the PDF file bytes are written.
     * @return The length of the PDF file saved
     * @throws IOException if there is some problem reading or writing the PDF data
     */
    public long saveToOutputStream(OutputStream out) throws IOException, InterruptedException {
        return writeToOutputStream(out, WriteMode.INCREMENT_UPDATE);
    }

    /**
     * Copies the pre-existing PDF file, and applies any updates to the specified OutputStream using the specified
     * write model.
     *
     * @param out       OutputStream to which the PDF file bytes are written.
     * @param writeMode write mode used to update the file with changes.
     * @return The length of the PDF file saved
     * @throws IOException if there is some problem reading or writing the PDF data
     */
    public long saveToOutputStream(OutputStream out, WriteMode writeMode) throws IOException, InterruptedException {
        return writeToOutputStream(out, writeMode);
    }

    /**
     * Gets an Image of the specified page.  The image size is automatically
     * calculated given the page boundary, user rotation and zoom.  The rendering
     * quality is defined by GraphicsRenderingHints.SCREEN.
     *
     * @param pageNumber     Page number of the page to capture the image rendering.
     *                       The page number is zero-based.
     * @param renderHintType Constant specified by the GraphicsRenderingHints class.
     *                       There are two possible entries, SCREEN and PRINT each with configurable
     *                       rendering hints settings.
     * @param pageBoundary   Constant specifying the page boundary to use when
     *                       painting the page content. Typically, use Page.BOUNDARY_CROPBOX.
     * @param userRotation   Rotation factor, in degrees, to be applied to the rendered page.
     *                       Arbitrary rotations are not currently supported for this method,
     *                       so only the following values are valid: 0.0f, 90.0f, 180.0f, 270.0f.
     * @param userZoom       Zoom factor to be applied to the rendered page.
     * @return an Image object of the current page.
     * @throws InterruptedException thread interrupted.
     */
    public Image getPageImage(int pageNumber,
                              final int renderHintType, final int pageBoundary,
                              float userRotation, float userZoom) throws InterruptedException {
        Page page = catalog.getPageTree().getPage(pageNumber);
        page.init();
        PDimension sz = page.getSize(pageBoundary, userRotation, userZoom);

        int pageWidth = (int) sz.getWidth();
        int pageHeight = (int) sz.getHeight();

        BufferedImage image = ImageUtility.createCompatibleImage(pageWidth, pageHeight);
        Graphics g = image.createGraphics();

        page.paint(g, renderHintType,
                pageBoundary, userRotation, userZoom);
        g.dispose();

        return image;
    }

    /**
     * Exposes a page's PageText object which can be used to get text with
     * in the PDF document.  The PageText.toString() is the simplest way to
     * get a pages text.  This utility call does not parse the whole stream
     * and is best suited for text extraction functionality as it faster then
     * #getPageViewText(int).
     *
     * @param pageNumber Page number of page in which text extraction will act on.
     *                   The page number is zero-based.
     * @return page PageText data Structure.
     * {@link #getPageViewText(int)}
     * @throws InterruptedException thread interrupted.
     */
    public PageText getPageText(int pageNumber) throws InterruptedException {
        PageTree pageTree = catalog.getPageTree();
        if (pageNumber >= 0 && pageNumber < pageTree.getNumberOfPages()) {
            Page pg = pageTree.getPage(pageNumber);
            return pg.getText();
        } else {
            return null;
        }
    }

    /**
     * Exposes a page's PageText object which can be used to get text with
     * in the PDF document.  The PageText.toString() is the simplest way to
     * get a pages text.  The pageText hierarchy can be used to search for
     * selected text or used to set text as highlighted.
     *
     * @param pageNumber Page number of page in which text extraction will act on.
     *                   The page number is zero-based.
     * @return page PageText data Structure.
     * @throws InterruptedException thread interrupted.
     */
    public PageText getPageViewText(int pageNumber) throws InterruptedException {
        PageTree pageTree = catalog.getPageTree();
        if (pageNumber >= 0 && pageNumber < pageTree.getNumberOfPages()) {
            Page pg = pageTree.getPage(pageNumber);
            return pg.getViewText();
        } else {
            return null;
        }
    }

    /**
     * States how the next full write should redact this document.  Optional: a document saved with
     * redaction annotations on it is redacted with the default options either way.
     *
     * @param redactionRequest what to redact and how, or null to go back to the defaults
     * @see org.icepdf.core.util.redaction.Redactor
     */
    public void setRedactionRequest(RedactionRequest redactionRequest) {
        this.redactionRequest = redactionRequest;
    }

    /**
     * @return the request set by {@link #setRedactionRequest}, or null
     */
    public RedactionRequest getRedactionRequest() {
        return redactionRequest;
    }

    /**
     * What the last write removed from this document.
     * <p>
     * Null until the document has been written with {@link WriteMode#FULL_UPDATE}, because that is
     * when redaction happens - an incremental update only appends, so it cannot remove anything.
     * Worth reading rather than assuming: it carries warnings for anything that degraded rather than
     * failing outright.
     *
     * @return the report from the last full write, or null if none has happened
     */
    public RedactionReport getRedactionReport() {
        return redactionReport;
    }

    /**
     * Records what a write removed.  Called by the writer.
     *
     * @param redactionReport report from the write that just happened
     */
    public void setRedactionReport(RedactionReport redactionReport) {
        this.redactionReport = redactionReport;
    }

    public boolean hasRedactions() {
        // check state manager first as this will be a bit cheaper than scanning each page in the document.
        if (stateManager.hasRedactions()) {
            return true;
        } else {
            PageTree pageTree = catalog.getPageTree();
            Page page;
            List<RedactionAnnotation> redactions;
            for (int i = 0, max = pageTree.getNumberOfPages(); i < max; i++) {
                page = pageTree.getPage(i);
                redactions = page.getRedactionAnnotations();
                if (redactions != null && !redactions.isEmpty()) {
                    return true;
                }
            }
            return false;
        }
    }


    /**
     * Gets the security manager for this document. If the document has no
     * security manager null is returned.
     *
     * @return security manager for document if available.
     */
    public SecurityManager getSecurityManager() {
        return library.getSecurityManager();
    }

    /**
     * Sets the security callback to be used for this document.  The security
     * callback allows a mechanism for prompting a user for a password if the
     * document is password protected.
     *
     * @param securityCallback a class which implements the SecurityCallback
     *                         interface.
     */
    public void setSecurityCallback(SecurityCallback securityCallback) {
        this.securityCallback = securityCallback;
    }

    /**
     * Gets the document's information as specified in the PTrailer in the document
     * hierarchy.
     *
     * @return document information
     * {@link PInfo}
     */
    public PInfo getInfo() {
        PTrailer pTrailer = crossReferenceRoot.getTrailerDictionary();
        if (pTrailer == null)
            return null;
        return pTrailer.getInfo();
    }

    public void deletePage(Page page) {
        if (page == null) {
            throw new IllegalStateException("Page must not be null");
        }
        PageRemovalModifier pageRemovalModifier = (PageRemovalModifier) ModifierFactory.getModifier(catalog, page);
        if (pageRemovalModifier != null) {
            pageRemovalModifier.modify(page);
        }
    }

    /**
     * Returns the document's information or create and set it if it doesn't exist
     *
     * @return The document information
     */
    public PInfo createOrGetInfo() {
        final PInfo info = getInfo();
        return Objects.requireNonNullElseGet(info, this::createInfo);
    }

    private PInfo createInfo() {
        final PInfo pInfo = new PInfo(library, new DictionaryEntries());
        final Reference pInfoReference = stateManager.getNewReferenceNumber();
        pInfo.setPObjectReference(pInfoReference);
        library.addObject(pInfo.getEntries(), pInfoReference);
        PTrailer pTrailer = crossReferenceRoot.getTrailerDictionary();
        if (pTrailer != null) {
            pTrailer.entries.put(PTrailer.INFO_KEY, pInfoReference);
        }
        return pInfo;
    }

    /**
     * Enables or disables the form widget annotation highlighting.  Generally not use for print but can be very
     * useful for highlight input fields in a Viewer application.
     *
     * @param highlight true to enable highlight mode, otherwise; false.
     */
    public void setFormHighlight(boolean highlight) {
        // iterate over the document annotations and set the appropriate highlight value.
        if (catalog != null && catalog.getInteractiveForm() != null) {
            InteractiveForm interactiveForm = catalog.getInteractiveForm();
            ArrayList<Object> widgets = interactiveForm.getFields();
            if (widgets != null) {
                for (Object widget : widgets) {
                    descendFormTree(widget, highlight);
                }
            }
        }
    }

    /**
     * Recursively set highlight on all the form fields.
     *
     * @param formNode root form node.
     */
    private void descendFormTree(Object formNode, boolean highLight) {
        if (formNode instanceof AbstractWidgetAnnotation) {
            ((AbstractWidgetAnnotation<?>) formNode).setEnableHighlightedWidget(highLight);
        } else if (formNode instanceof FieldDictionary) {
            // iterate over the kid's array.
            FieldDictionary child = (FieldDictionary) formNode;
            formNode = child.getKids();
            if (formNode != null) {
                ArrayList kidsArray = (ArrayList) formNode;
                for (Object kid : kidsArray) {
                    if (kid instanceof Reference) {
                        kid = library.getObject((Reference) kid);
                    }
                    if (kid instanceof AbstractWidgetAnnotation) {
                        ((AbstractWidgetAnnotation<?>) kid).setEnableHighlightedWidget(highLight);
                    } else if (kid instanceof FieldDictionary) {
                        descendFormTree(kid, highLight);
                    }
                }
            }

        }
    }

    /**
     * Gets a vector of Images where each index represents an image  inside
     * the specified page.  The images are returned in the size in which they
     * where embedded in the PDF document, which may be different than the
     * size displayed when the complete PDF page is rendered.
     *
     * @param pageNumber page number to act on.  Zero-based page number.
     * @return vector of Images inside the current page
     * @throws InterruptedException thread interrupted.
     */
    public List<Image> getPageImages(int pageNumber) throws InterruptedException {
        Page pg = catalog.getPageTree().getPage(pageNumber);
        pg.init();
        return pg.getImages();
    }

    /**
     * Gets the Document Catalog's PageTree entry as specified by the Document
     * hierarchy.  The PageTree can be used to obtain detailed information about
     * the Page object which makes up the document.
     *
     * @return PageTree specified by the document hierarchy. Null if the document
     * has not yet loaded or the catalog can not be found.
     */
    public PageTree getPageTree() {
        if (catalog != null) {
            PageTree pageTree = catalog.getPageTree();
            if (pageTree != null) {
                pageTree.setWatermarkCallback(watermarkCallback);
            }
            return pageTree;
        } else {
            return null;
        }
    }

    /**
     * Gets the Document's Catalog as specified by the Document hierarchy. The
     * Catalog can be used to traverse the Document's hierarchy.
     *
     * @return document's Catalog object; null, if one does not exist.
     */
    public Catalog getCatalog() {
        return catalog;
    }

    /**
     * Sets the caching mode when handling file loaded by a URI.  If enabled
     * URI streams will be cached to disk, otherwise they will be stored in
     * memory. This method must be set before a call to setByteArray() or
     * setInputStream() is called.
     *
     * @param cachingEnabled true to enable, otherwise false.
     */
    public static void setCachingEnabled(boolean cachingEnabled) {
        isCachingEnabled = cachingEnabled;
    }
}
