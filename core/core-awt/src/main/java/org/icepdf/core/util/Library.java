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
package org.icepdf.core.util;

import org.icepdf.core.SecurityCallback;
import org.icepdf.core.exceptions.PDFSecurityException;
import org.icepdf.core.io.source.DocumentSource;
import org.icepdf.core.io.source.HintTables;
import org.icepdf.core.io.source.LinearizationParameters;
import org.icepdf.core.io.source.RangeFetchException;
import org.icepdf.core.pobjects.*;
import org.icepdf.core.pobjects.acroform.InteractiveForm;
import org.icepdf.core.pobjects.acroform.SignatureHandler;
import org.icepdf.core.pobjects.annotations.Annotation;
import org.icepdf.core.pobjects.fonts.Font;
import org.icepdf.core.pobjects.fonts.FontDescriptor;
import org.icepdf.core.pobjects.graphics.CmykColorConverter;
import org.icepdf.core.pobjects.graphics.DeviceCMYK;
import org.icepdf.core.pobjects.graphics.ICCBased;
import org.icepdf.core.pobjects.graphics.images.ImageStream;
import org.icepdf.core.pobjects.graphics.images.references.ImagePool;
import org.icepdf.core.pobjects.security.JceProvider;
import org.icepdf.core.pobjects.security.SecurityManager;
import org.icepdf.core.pobjects.structure.CrossReference;
import org.icepdf.core.pobjects.structure.CrossReferenceBase;
import org.icepdf.core.pobjects.structure.CrossReferenceCompressedEntry;
import org.icepdf.core.pobjects.structure.CrossReferenceEntry;
import org.icepdf.core.pobjects.structure.CrossReferenceRoot;
import org.icepdf.core.pobjects.structure.CrossReferenceUsedEntry;
import org.icepdf.core.pobjects.structure.Header;
import org.icepdf.core.pobjects.structure.Indexer;
import org.icepdf.core.pobjects.structure.exceptions.CrossReferenceStateException;
import org.icepdf.core.pobjects.structure.exceptions.ObjectStateException;
import org.icepdf.core.util.parser.object.ObjectLoader;
import org.icepdf.core.util.parser.object.Parser;

import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * <p>The <code>Library</code> class acts a central repository for the access
 * of PDF objects in a document.  The Library class has many utility methods
 * which are designed to access PDF objects as easily as possible.  The
 * <code>Library</code> class has direct access to the PDF file and loads the
 * needed objects from the file system when needed. </p>
 *
 * @since 1.0
 */
public class Library {

    private static final Logger logger = Logger.getLogger(Library.class.getName());

    protected static ThreadPoolExecutor commonThreadPool;
    protected static ThreadPoolExecutor imageThreadPool;

    public static int commonPoolThreads;
    public static int imagePoolThreads;
    private static final long KEEP_ALIVE_TIME = 90;

    // Thread pool sizing.  When the size properties below are not set explicitly, both pools are
    // auto-sized from the host's CPU count: one thread per core less one (leaving a core for the
    // Swing/AWT event dispatch thread during a busy thumbnail or page sweep), floored at
    // PoolSizing.MIN_THREADS and capped at the value of THREAD_POOL_CAP_PROPERTY (default
    // DEFAULT_THREAD_POOL_CAP).  The cap is deliberately conservative: each in-flight page render
    // and image decode holds a full BufferedImage, so raising it past 8 warrants heap measurement
    // first.  An explicitly set size property is always honoured as-is.  See PoolSizing.
    public static final String COMMON_POOL_SIZE_PROPERTY = "org.icepdf.core.library.threadPoolSize";
    public static final String IMAGE_POOL_SIZE_PROPERTY = "org.icepdf.core.library.imageThreadPoolSize";
    public static final String THREAD_POOL_CAP_PROPERTY = "org.icepdf.core.library.threadPoolCap";
    static final int DEFAULT_THREAD_POOL_CAP = 8;

    static {
        commonPoolThreads = resolvePoolSize(COMMON_POOL_SIZE_PROPERTY).threads();
        imagePoolThreads = resolvePoolSize(IMAGE_POOL_SIZE_PROPERTY).threads();
        JceProvider.loadProvider();
    }

    /**
     * Resolves one of the core pools' sizes with {@link PoolSizing}: the given property if set,
     * otherwise {@code cores - 1} within {@code [PoolSizing.MIN_THREADS, cap]}, the cap from
     * {@link #THREAD_POOL_CAP_PROPERTY}.
     *
     * @param sizeProperty {@link #COMMON_POOL_SIZE_PROPERTY} or {@link #IMAGE_POOL_SIZE_PROPERTY}
     * @return the resolved size and where it came from
     */
    public static PoolSizing.Size resolvePoolSize(String sizeProperty) {
        // leave a core for the event dispatch thread during large render/thumbnail sweeps.
        return PoolSizing.resolve(sizeProperty, THREAD_POOL_CAP_PROPERTY, DEFAULT_THREAD_POOL_CAP, cores -> cores - 1);
    }

    private final ConcurrentHashMap<Reference, java.lang.ref.Reference<Object>> objectStore =
            new ConcurrentHashMap<>(1024);
    // Soft (not weak): an ICCBased colour space is expensive to build (parses an
    // ICC_Profile), so keep it across normal GC and only reclaim under real memory
    // pressure, rather than re-parsing on the next GC as a weak reference would.
    private final ConcurrentHashMap<Reference, SoftReference<ICCBased>> lookupReference2ICCBased =
            new ConcurrentHashMap<>(256);

    private Header fileHeader;
    private String fileOrigin;

    private final DocumentSource documentSource = new DocumentSource();
    // Set while this thread is rebuilding the cross-reference table.  The indexer parses objects as it goes
    // (an indirect stream /Length, the catalog search) and those lookups still go through the old, broken
    // table; a failure there must not start another rebuild, or the rebuild recurses until the stack overflows.
    private final ThreadLocal<Boolean> rebuildingCrossReference = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private CrossReferenceRoot crossReferenceRoot;
    // where each object starts (see objectStarts), and the index they were read from
    private volatile int[] objectStarts;
    // the hint tables (a HintTables, or NO_HINT_TABLES once read and found wanting), see getHintTables
    private volatile Object hintTables;
    private volatile CrossReferenceRoot objectStartsRoot;

    private final ObjectLoader objectLoader;

    private Catalog catalog;

    // DeviceCMYK's conversion for this document: the output intent's profile or the default (GH-647);
    // resolved on first use, once the catalog is known
    private final Object cmykColorConverterLock = new Object();
    private volatile boolean cmykColorConverterResolved;
    private CmykColorConverter cmykColorConverter;

    private SecurityManager securityManager;

    // handles signature validation and signing.
    private final SignatureHandler signatureHandler;
    private final SignatureManager signatureManager;

    // signature permissions
    private Permissions permissions;

    // state manager reference needed by most classes to properly managed state
    // changes and new object creation
    public StateManager stateManager;

    private boolean isEncrypted;
    private boolean isLinearTraversal;
    private final ImagePool imagePool;

    /**
     * Creates a new instance of a Library.
     */
    public Library() {
        objectLoader = new ObjectLoader(this);
        // set Catalog memory Manager and cache manager.
        imagePool = new ImagePool();
        signatureHandler = new SignatureHandler();
        signatureManager = new SignatureManager(this);
    }

    /**
     * Gets the object specified by the reference.
     *
     * @param reference reference to a PDF object in the document structure.
     * @return PDF object dictionary that the reference refers to.  Null if the
     * object reference can not be found.
     */
    public Object getObject(Reference reference) {
        PObject pObject = getObject(reference, null, true);
        return pObject != null ? pObject.getObject() : null;
    }

    public PObject getPObject(Reference reference) {
        return getObject(reference, null, true);
    }

    /**
     * Retrieves object from library.
     *
     * @param reference reference to resolve
     * @param useCache  use cached values which maybe fully parsed objects not the original data structures.
     * @return resolved reference or null if objects could not be found.
     */
    public PObject getPObject(Reference reference, boolean useCache) {
        return getObject(reference, null, useCache);
    }

    private PObject getObject(Reference reference, Name hint, boolean useCache) {
        Object obj;
        // check stateManager first to allow for annotations to be injected
        // from a separate file.
        if (stateManager != null) {
            if (stateManager.contains(reference)) {
                obj = stateManager.getChange(reference);
                if (obj != null) {
                    return ((StateManager.Change) obj).getPObject();
                }
                obj = stateManager.getTempChange(reference);
                if (obj != null) {
                    return (PObject) obj;
                }
                return null;
            }
        }
        // check cache for initiated object.
        java.lang.ref.Reference<Object> obRef = useCache ? objectStore.get(reference) : null;
        obj = obRef != null ? obRef.get() : null;
        if (obj == null && crossReferenceRoot != null) {
            try {
                obj = crossReferenceRoot.loadObject(objectLoader, reference, hint);
            } catch (RangeFetchException e) {
                // the bytes of a remote document didn't arrive: the file isn't damaged, and rebuilding its index
                // would only fetch everything; the next look may succeed (GH-662)
                logger.log(Level.WARNING, e, () -> "Could not fetch " + reference + originSuffix());
                return null;
            } catch (ObjectStateException | CrossReferenceStateException | IOException e) {
                if (rebuildingCrossReference.get()) {
                    // already rebuilding on this thread; the new table isn't in place yet, so just miss.
                    logger.log(Level.FINER, e, () -> "Could not load " + reference + " during reindex.");
                    return null;
                }
                // a null object is ok in this case we are looking at likely an incorrectly indexed file.
                logger.warning(() -> "Cross reference indexing failed loading " + reference +
                        ", reindexing file." + originSuffix());
                logger.log(Level.FINE, "Cross reference failure", e);
                try {
                    rebuildCrossReferenceTable();
                    // try one more time
                    obj = crossReferenceRoot.loadObject(objectLoader, reference, hint);
                } catch (IOException | CrossReferenceStateException | ObjectStateException e1) {
                    logger.log(Level.WARNING, e1, () -> "Linear traversal of file failed, can not load " +
                            reference + originSuffix());
                    return null;
                }
            } catch (ClassCastException e) {
                logger.log(Level.WARNING, e,
                        () -> "Failed to load object, likely malformed. " + reference + originSuffix());
                return null;
            }
            if (obj == null) return null;
            // keep expensive like fonts, images, page tree
            PObject object = ((PObject) obj);
            // Atomic publish + converge on a single instance per reference.  The
            // get()/load()/put() above is not atomic, so two threads that both
            // miss the cache each load a fresh copy of the same object.  Handing
            // both copies out let, e.g., two Page instances for one reference run
            // their synchronized init() concurrently (different monitors) and
            // corrupt shared state -- a ConcurrentModificationException on the
            // shared /Annots list, or missing content when one duplicate disposes
            // a content stream another is still parsing.  Here the loser discards
            // its copy and returns the instance the winner published, so callers
            // always observe exactly one instance of a given reference.  No lock
            // is held across load() (object loading re-enters getObject for object
            // streams and malformed files can contain reference cycles, so a
            // load-time lock could deadlock); the rare double-load is only wasted
            // parsing, never a duplicate live instance.
            // The cache holds the object itself, not its PObject wrapper: callers keep only the object, so
            // nothing held a weakly cached wrapper and every GC emptied the entry while the object was still
            // in use.  The next lookup then loaded a second instance - a second TilingPattern, initialised
            // from a different graphics state, painted one icon of 2011-ski-yoho_en.pdf differently on a
            // cold start.  A hit gets a new wrapper (below), as objects added with addObject always have.
            java.lang.ref.Reference<Object> newRef = isSoftReferenceAble(object)
                    ? new SoftReference<>(object.getObject()) : new WeakReference<>(object.getObject());
            if (!useCache) {
                objectStore.put(reference, newRef);
                return object;
            }
            while (true) {
                java.lang.ref.Reference<Object> prevRef = objectStore.putIfAbsent(reference, newRef);
                if (prevRef == null) {
                    // we won: ours is the published instance.
                    return object;
                }
                Object published = prevRef.get();
                if (published != null) {
                    // another thread already published; use it, discard ours.
                    return published instanceof PObject
                            ? (PObject) published : new PObject(published, reference);
                }
                // prevRef referent was GC'd; atomically replace the stale entry.
                if (objectStore.replace(reference, prevRef, newRef)) {
                    return object;
                }
                // lost the replace race; retry.
            }
        }
        if (obj instanceof PObject) {
            return (PObject) obj;
        } else if (obj instanceof Reference) {
            Reference secondReference = (Reference) obj;
            logger.log(Level.WARNING, () -> "Found a reference to a reference: " + secondReference);
            return getPObject(secondReference);
        }
        return new PObject(obj, reference);
    }

    private boolean isSoftReferenceAble(PObject pObject) {
        Object object = pObject.getObject();
        if (object instanceof Dictionary) {
            DictionaryEntries entries = ((Dictionary) object).getEntries();
            Name type = getName(entries, Dictionary.TYPE_KEY);
            if (type != null) {
                return type.equals(Font.TYPE) ||
                        type.equals(PageTree.TYPE) ||
                        type.equals(Annotation.TYPE) ||
                        type.equals(ImageStream.TYPE_VALUE) ||
                        type.equals(Catalog.TYPE);
            } else {
                return false;
            }

        }
        return false;
    }

    public CrossReferenceRoot rebuildCrossReferenceTable()
            throws IOException, CrossReferenceStateException {
        Indexer indexer = new Indexer(this);
        boolean outermost = !rebuildingCrossReference.get();
        rebuildingCrossReference.set(Boolean.TRUE);
        try {
            // indexing scans every byte: a range source fetches the rest first (GH-662)
            documentSource.ensureAll();
            synchronized (documentSource.getLock()) {
                crossReferenceRoot = indexer.indexObjects(documentSource.getBuffer());
                setCrossReferenceRoot(crossReferenceRoot);
            }
        } finally {
            if (outermost) {
                rebuildingCrossReference.remove();
            }
        }
        return crossReferenceRoot;
    }

    /**
     * Indexes the object streams of an encrypted file whose index was rebuilt before its security handler was set
     * up; see {@link Indexer#indexDeferredObjectStreams}.  Does nothing if no pass is pending.
     */
    public void indexDeferredObjectStreams() {
        CrossReferenceRoot root = crossReferenceRoot;
        if (root == null || root.getDeferredObjectStreams() == null) {
            return;
        }
        synchronized (documentSource.getLock()) {
            new Indexer(this).indexDeferredObjectStreams(root, documentSource.getBuffer());
        }
    }

    /** " (origin)" for log messages, or "" when the document's origin isn't known. */
    private String originSuffix() {
        return fileOrigin != null ? " (" + fileOrigin + ")" : "";
    }

    public String getFileOrigin() {
        return fileOrigin;
    }

    public void setCrossReferenceRoot(CrossReferenceRoot crossReferenceRoot) {
        this.crossReferenceRoot = crossReferenceRoot;
    }

    public CrossReferenceRoot getCrossReferenceRoot() {
        return crossReferenceRoot;
    }

    /**
     * Utility method for building the SecurityManager if the document
     * contains a crypt entry in the PTrailer.
     *
     * @param documentTrailer document trailer
     * @return true if created, false otherwise
     * @throws PDFSecurityException if there is an issue finding encryption libraries.
     */
    public boolean makeSecurityManager(PTrailer documentTrailer) throws PDFSecurityException {
        /*
          Before a security manager can be created or needs to be created
          we need the following
               1.  The trailer object must have an encrypt entry
               2.  The trailer object must have an ID entry
         */
        boolean madeSecurityManager = false;
        DictionaryEntries encryptDictionary = documentTrailer.getEncrypt();
        List fileID = documentTrailer.getID();
        // check for a missing file ID.
        if (fileID == null) {
            // we have a couple malformed documents that don't specify a FILE ID.
            // but proving two empty string allows the document to be decrypted.
            fileID = new ArrayList(2);
            fileID.add(new LiteralStringObject(""));
            fileID.add(new LiteralStringObject(""));
        }

        if (encryptDictionary != null) {
            // create new security manager
            securityManager = new SecurityManager(this, encryptDictionary, fileID);
            madeSecurityManager = true;
        }
        return madeSecurityManager;
    }

    /**
     * Initializes permission object as it is uses with encrypt permission to define
     * document characteristics at load time.
     *
     * @return true if permissions where found, false otherwise.
     */
    public boolean configurePermissions() {
        if (catalog != null) {
            Permissions permissions = catalog.getPermissions();
            if (permissions != null) {
                this.permissions = permissions;
                logger.finer(() -> "Document perms dictionary found and configured. ");
                return true;
            }
        }
        return false;
    }

    /**
     * If the document has a SecurityManager it is encrypted and as a result the
     * following method is used with the SecurityCallback to prompt a user for
     * a password if needed.
     *
     * @throws PDFSecurityException error during authorization manager setup
     */
    public void attemptAuthorizeSecurityManager(Document document, SecurityCallback securityCallback) throws PDFSecurityException {
        // check if PDF is password protected, by passing in black
        // password
        if (!securityManager.isAuthorized("")) {
            // count password tries
            int count = 1;
            // store temporary password
            String password;

            // Give user 3 chances to type the correct password
            // before throwing security exceptions
            while (true) {
                // Display password dialog
                // make sure a callback has been set.
                if (securityCallback != null) {
                    password = securityCallback.requestPassword(document);
                    if (password == null) {
                        throw new PDFSecurityException("Encryption error");
                    }
                } else {
                    throw new PDFSecurityException("Encryption error");
                }

                // Verify new password,  proceed if authorized,
                //    fatal exception otherwise.
                if (securityManager.isAuthorized(password)) {
                    break;
                }
                count++;
                // after 3 tries throw an error.
                if (count > 3) {
                    throw new PDFSecurityException("Encryption error");
                }
            }
        }

        // set the encryption flag on catalog
        setEncrypted(true);
    }

    /**
     * The bytes of the document being read.  Internal: the returned type lives in a package core does not
     * export and will change when documents can be read lazily; see {@link DocumentSource}.
     *
     * @return this document's byte source.
     */
    public DocumentSource getDocumentSource() {
        return documentSource;
    }

    public void setFileOrigin(String fileOrigin) {
        this.fileOrigin = fileOrigin;
    }

    public Header getFileHeader() {
        return fileHeader;
    }

    public void setFileHeader(Header header) {
        this.fileHeader = header;
    }

    /**
     * Utility method for displaying debug info related to PDF object loading.
     *
     * @param ob object to show debug information for
     */
    private void printObjectDebug(Object ob) {
        if (ob == null) {
            logger.finer("null object found");
        } else if (ob instanceof PObject) {
            PObject tmp = (PObject) ob;
            logger.finer(tmp.getReference() + " " + tmp);
        } else if (ob instanceof Dictionary) {
            Dictionary tmp = (Dictionary) ob;
            logger.finer(tmp.getPObjectReference() + " " + tmp);
        } else {
            logger.finer(ob.getClass() + " " + ob);
        }
    }

    /**
     * Gets the PDF object specified by the <code>key</code> in the dictionary
     * entries.  If the key value is a reference, the object that the reference
     * points to is returned.
     *
     * @param dictionaryEntries the dictionary entries to look up the key in.
     * @param key               string value representing the dictionary key.
     * @return PDF object that the key references.
     */
    public Object getObject(DictionaryEntries dictionaryEntries, Name key) {
        if (dictionaryEntries == null) {
            return null;
        }
        Object o = dictionaryEntries.get(key);
        if (o == null) {
            return null;
        }
        if (o instanceof Reference) {
            o = getObject((Reference) o);
        }
        if (o instanceof StateManager.Change) {
            o = ((StateManager.Change) o).getPObject().getObject();
        }
        if (o instanceof PObject) {
            o = ((PObject) o).getObject();
        }
        return o;
    }

    /**
     * Test to see if the given key is a reference and not an inline dictionary
     *
     * @param dictionaryEntries dictionary to test
     * @param key               dictionary key
     * @return true if the key value exists and is a reference, false if the
     * dictionaryEntries are null or the key references an inline dictionary
     */
    public boolean isReference(DictionaryEntries dictionaryEntries, Name key) {
        return dictionaryEntries != null &&
                dictionaryEntries.get(key) instanceof Reference;

    }

    /**
     * Gets the reference association of the key if any.  This method is usual
     * used in combination with #isReference to get and assign the Reference
     * for a given PObject.
     *
     * @param dictionaryEntries dictionary to search in.
     * @param key               key to search for in dictionary.
     * @return reference of the object that key points if any.  Null if the key
     * points to an inline dictionary and not a reference.
     */
    public Reference getReference(DictionaryEntries dictionaryEntries, Name key) {
        Object ref = dictionaryEntries.get(key);
        if (ref instanceof Reference) {
            return (Reference) ref;
        } else {
            return null;
        }
    }

    /**
     * Gets the state manager class which keeps track of changes PDF objects.
     *
     * @return document state manager
     */
    public StateManager getStateManager() {
        return stateManager;
    }

    /**
     * Sets the document state manager so that all object can access the
     * state manager via the central library instance.
     *
     * @param stateManager reference to the state change class
     */
    public void setStateManager(StateManager stateManager) {
        this.stateManager = stateManager;
    }

    /**
     * Gets the PDF object that the <code>referenceObject</code> references.
     *
     * @param referenceObject reference object.
     * @return PDF object that <code>referenceObject</code> references.  If
     * <code>referenceObject</code> is not an instance of a Reference, the
     * original <code>referenceObject</code> is returned.
     */
    public Object getObject(Object referenceObject) {
        if (referenceObject instanceof Reference) {
            return getObject((Reference) referenceObject);
        }
        return referenceObject;
    }

    /**
     * Tests if the given key will return a non-null PDF object from the
     * specified dictionary entries.  A null PDF object would result if no
     * PDF object could be found with the specified key.
     *
     * @param dictionaryEntries dictionary entries
     * @param key               dictionary key
     * @return true, if the key's value is non-null PDF object; false, otherwise.
     */
    public boolean isValidEntry(DictionaryEntries dictionaryEntries, Name key) {
        if (dictionaryEntries == null) {
            return false;
        }
        Object o = dictionaryEntries.get(key);
        return o != null && (!(o instanceof Reference) || isValidEntry((Reference) o));
    }

    /**
     * Fetches the start of these objects in parallel, for a document still being fetched (GH-662); the objects
     * then parse without waiting on the network. An object in an object stream brings the start of its stream.
     * For any other document it does nothing.
     *
     * @param references objects about to be read
     */
    public void prefetchObjects(Collection<Reference> references) {
        if (documentSource.isComplete() || references.isEmpty() || crossReferenceRoot == null) {
            return;
        }
        int[] offsets = new int[references.size()];
        int count = 0;
        Set<Reference> streams = new HashSet<>();
        for (Reference reference : references) {
            CrossReferenceEntry entry = findEntry(reference);
            if (entry instanceof CrossReferenceCompressedEntry) {
                Reference stream = ((CrossReferenceCompressedEntry) entry).getObjectNumberOfContainingObjectStream();
                entry = streams.add(stream) ? findEntry(stream) : null;
            }
            if (entry instanceof CrossReferenceUsedEntry) {
                offsets[count++] = ((CrossReferenceUsedEntry) entry).getFilePositionOfObject();
            }
        }
        documentSource.prefetch(Arrays.copyOf(offsets, count));
    }

    /**
     * Fetches these objects whole in parallel, for a document still being fetched (GH-707): each from its start to
     * the next object's start in the cross-reference, which is where it ends, so an object and its stream arrive
     * in one request rather than its dictionary first and then its stream. An object in an object stream brings
     * the whole stream. For any other document it does nothing.
     *
     * @param references objects about to be read
     */
    public void prefetchWholeObjects(Collection<Reference> references) {
        if (documentSource.isComplete() || references.isEmpty() || crossReferenceRoot == null) {
            return;
        }
        int[] starts = objectStarts();
        int length = documentSource.getBuffer().capacity();
        List<int[]> ranges = new ArrayList<>(references.size());
        Set<Reference> streams = new HashSet<>();
        for (Reference reference : references) {
            CrossReferenceEntry entry = findEntry(reference);
            if (entry instanceof CrossReferenceCompressedEntry) {
                Reference stream = ((CrossReferenceCompressedEntry) entry).getObjectNumberOfContainingObjectStream();
                entry = streams.add(stream) ? findEntry(stream) : null;
            }
            if (entry instanceof CrossReferenceUsedEntry) {
                int start = ((CrossReferenceUsedEntry) entry).getFilePositionOfObject();
                if (start < 0 || start >= length) {
                    continue;
                }
                // the first start after this one; past the last object, the end of the file
                int next = Arrays.binarySearch(starts, start + 1);
                next = next >= 0 ? next : -next - 1;
                long end = next < starts.length ? starts[next] : length;
                // a damaged or sparse table can leave a long gap: past this much, the rest is read when parsed
                ranges.add(new int[]{start, (int) Math.min(end, (long) start + MAX_WHOLE_OBJECT)});
            }
        }
        documentSource.prefetchRanges(ranges);
    }

    /**
     * @return a linearized file's hint tables (GH-707), or null for a file that isn't linearized, was changed
     * after it was (its length isn't {@code /L}), or whose tables can't be read or don't hold together. Read
     * once, on first use.
     */
    public HintTables getHintTables() {
        Object tables = hintTables;
        if (tables == null) {
            synchronized (this) {
                tables = hintTables;
                if (tables == null) {
                    tables = readHintTables();
                    hintTables = tables != null ? tables : NO_HINT_TABLES;
                }
            }
        }
        return tables instanceof HintTables ? (HintTables) tables : null;
    }

    private HintTables readHintTables() {
        try {
            if (documentSource.getBase() != 0) {
                return null; // junk before the header: the hints' offsets would all be off by it
            }
            ByteBuffer buffer = documentSource.getBuffer().duplicate();
            int length = buffer.capacity();
            documentSource.ensure(0, LinearizationParameters.SEARCH);
            byte[] head = new byte[Math.min(length, LinearizationParameters.SEARCH)];
            buffer.position(0);
            buffer.get(head);
            LinearizationParameters parameters = LinearizationParameters.read(head);
            if (parameters == null || !parameters.isCurrent(length) || parameters.getHints() == null) {
                return null;
            }
            long[] h = parameters.getHints();
            Stream primary = hintStream(h[0], length);
            if (primary == null) {
                return null;
            }
            byte[] hints = primary.getDecodedStreamBytes();
            if (h.length == 4) {
                Stream overflow = hintStream(h[2], length);
                if (overflow == null) {
                    return null;
                }
                byte[] more = overflow.getDecodedStreamBytes();
                byte[] joined = Arrays.copyOf(hints, hints.length + more.length);
                System.arraycopy(more, 0, joined, hints.length, more.length);
                hints = joined;
            }
            Object shared = primary.getEntries().get(HINT_SHARED_KEY);
            if (!(shared instanceof Number)) {
                return null;
            }
            HintTables tables = HintTables.read(hints, ((Number) shared).intValue(), parameters,
                    this::uncompressedOffset);
            if (tables == null) {
                logger.fine(() -> "Hint tables don't hold together" + originSuffix());
            }
            return tables;
        } catch (IOException | ObjectStateException | RuntimeException e) {
            logger.log(Level.FINE, e, () -> "Hint tables not read" + originSuffix());
            return null;
        }
    }

    /** @return where the cross-reference has object {@code number} 0, or -1 when it's compressed or missing */
    private long uncompressedOffset(int number) {
        CrossReferenceEntry entry = findEntry(new Reference(number, 0));
        return entry instanceof CrossReferenceUsedEntry
                ? ((CrossReferenceUsedEntry) entry).getFilePositionOfObject() : -1;
    }

    private Stream hintStream(long offset, int length) throws IOException, ObjectStateException {
        if (offset <= 0 || offset >= length) {
            return null;
        }
        PObject object = new Parser(this).getPObject(documentSource.getBuffer().duplicate(), (int) offset);
        return object != null && object.getObject() instanceof Stream ? (Stream) object.getObject() : null;
    }

    private static final Name HINT_SHARED_KEY = new Name("S");
    // read and found wanting, as opposed to not read yet (null)
    private static final Object NO_HINT_TABLES = new Object();

    /** The most {@link #prefetchWholeObjects} fetches for one object ahead of reading it. */
    static final int MAX_WHOLE_OBJECT = 8 * 1024 * 1024;

    /**
     * @return where every object and cross-reference section starts, in every revision, sorted: an object ends
     * where the next of these begins
     */
    private int[] objectStarts() {
        CrossReferenceRoot root = crossReferenceRoot;
        int[] starts = objectStarts;
        if (starts != null && objectStartsRoot == root) {
            return starts;
        }
        TreeSet<Integer> found = new TreeSet<>();
        try {
            for (CrossReference crossReference : root.getCrossReferences()) {
                if (crossReference instanceof CrossReferenceBase) {
                    found.add(((CrossReferenceBase) crossReference).getXrefStartPos());
                }
                for (CrossReferenceEntry entry : crossReference.getEntries().values()) {
                    if (entry instanceof CrossReferenceUsedEntry) {
                        found.add(((CrossReferenceUsedEntry) entry).getFilePositionOfObject());
                    }
                }
            }
        } catch (RuntimeException e) {
            logger.log(Level.FINE, "Cross-reference read for object extents failed", e);
        }
        starts = found.stream().mapToInt(Integer::intValue).filter(i -> i > 0).toArray();
        objectStarts = starts;
        objectStartsRoot = root;
        return starts;
    }

    private CrossReferenceEntry findEntry(Reference reference) {
        try {
            for (CrossReference crossReference : crossReferenceRoot.getCrossReferences()) {
                CrossReferenceEntry entry = crossReference.getEntry(reference);
                if (entry != null) {
                    return entry;
                }
            }
        } catch (ObjectStateException | CrossReferenceStateException | IOException | RuntimeException e) {
            logger.log(Level.FINE, "No cross-reference entry to prefetch " + reference, e);
        }
        return null;
    }

    public int getOffset(Reference reference) throws CrossReferenceStateException, ObjectStateException, IOException {
        return crossReferenceRoot.getObjectOffset(objectLoader, reference, null);
    }

    /**
     * Tests if there exists a cross-reference entry for this reference.
     *
     * @param reference reference to a PDF object in the document structure.
     * @return true, if a cross-reference entry exists for this reference; false, otherwise.
     */
    public boolean isValidEntry(Reference reference) {
        try {
            java.lang.ref.Reference<Object> ob = objectStore.get(reference);
            return (ob != null && ob.get() != null) ||
                    crossReferenceRoot.loadObject(objectLoader, reference, null) != null;
        } catch (ObjectStateException | CrossReferenceStateException | IOException e) {
            return false;
        }
    }

    /**
     * Gets a Number specified by the <code>key</code> in the dictionary
     * entries.  If the key value is a reference, the Number object that the
     * reference points to is returned.
     *
     * @param dictionaryEntries the dictionary entries to look up the key in.
     * @param key               string value representing the dictionary key.
     * @return Number object if a valid key;  null, if the key does not point
     * to Number or is invalid.
     */
    public Number getNumber(DictionaryEntries dictionaryEntries, Name key) {
        Object o = getObject(dictionaryEntries, key);
        if (o instanceof Number)
            return (Number) o;
        return null;
    }

    /**
     * Gets a Boolean specified by the <code>key</code> in the dictionary
     * entries.  If the key value is a reference, the Boolean object that the
     * reference points to is returned.
     *
     * @param dictionaryEntries the dictionary entries to look up the key in.
     * @param key               string value representing the dictionary key.
     * @return Number object if a valid key;  null, if the key does not point
     * to Number or is invalid.
     */
    public Boolean getBoolean(DictionaryEntries dictionaryEntries, Name key) {
        Object o = getObject(dictionaryEntries, key);
        if (o instanceof String)
            return Boolean.valueOf((String) o);
        else return o instanceof Boolean && (Boolean) o;
    }

    /**
     * Gets a float specified by the <code>key</code> in the dictionary
     * entries.  If the key value is a reference, the object that the
     * reference points to is returned.
     *
     * @param dictionaryEntries the dictionary entries to look up the key in.
     * @param key               string value representing the dictionary key.
     * @return float value if a valid key;  null, if the key does not point
     * to a float or is invalid.
     */
    public float getFloat(DictionaryEntries dictionaryEntries, Name key) {
        Number n = getNumber(dictionaryEntries, key);
        return (n != null) ? n.floatValue() : 0.0f;
    }

    /**
     * Gets an int specified by the <code>key</code> in the dictionary
     * entries.  If the key value is a reference, the object that the
     * reference points to is returned.
     *
     * @param dictionaryEntries the dictionary entries to look up the key in.
     * @param key               string value representing the dictionary key.
     * @return int value if a valid key,  zero if the key does not point
     * to an int or is invalid.
     */
    public int getInt(DictionaryEntries dictionaryEntries, Name key) {
        Number n = getNumber(dictionaryEntries, key);
        return (n != null) ? n.intValue() : 0;
    }

    /**
     * Gets a float specified by the <code>key</code> in the dictionary
     * entries.  If the key value is a reference, the object that the
     * reference points to is returned.
     *
     * @param dictionaryEntries the dictionary entries to look up the key in.
     * @param key               string value representing the dictionary key.
     * @return float value if a valid key;  null, if the key does not point
     * to a float or is invalid.
     */
    public long getLong(DictionaryEntries dictionaryEntries, Name key) {
        Number n = getNumber(dictionaryEntries, key);
        return (n != null) ? n.longValue() : 0L;
    }

    /**
     * Gets a Name specified by the <code>key</code> in the dictionary
     * entries.  If the key value is a reference, the Name object that the
     * reference points to is returned.
     *
     * @param dictionaryEntries the dictionary entries to look up the key in.
     * @param key               string value representing the dictionary key.
     * @return Name object if a valid key;  null, if the key does not point
     * to Name or is invalid.
     */
    public Name getName(DictionaryEntries dictionaryEntries, Name key) {
        Object o = getObject(dictionaryEntries, key);
        if (o != null) {
            if (o instanceof Name) {
                return (Name) o;
            }
        }
        return null;
    }

    /**
     * Gets a text string specified by the <code>key</code> in the dictionary
     * entries.  If the key value is a reference, the string object that the
     * reference points to is returned.
     *
     * @param dictionaryEntries the dictionary entries to look up the key in.
     * @param key               string value representing the dictionary key.
     * @return string object if a valid key;  null, if the key does not point
     * to Name or is invalid.
     */
    public String getString(DictionaryEntries dictionaryEntries, Name key) {
        Object o = getObject(dictionaryEntries, key);
        if (o != null) {
            if (o instanceof String) {
                return ((String) o);
            } else if (o instanceof StringObject) {
                return ((StringObject) o).getDecryptedLiteralString(securityManager);
            } else if (o instanceof Name) {
                return ((Name) o).getName();
            }
        }
        return null;
    }

    /**
     * Gets a dictionary specified by the <code>key</code> in the dictionary
     * entries.  If the key value is a reference, the dictionary object that the
     * reference points to is returned.
     *
     * @param dictionaryEntries the dictionary entries to look up the key in.
     * @param key               string value representing the dictionary key.
     * @return dictionary object if a valid key;  null, if the key does not point
     * to dictionary or is invalid.
     */
    public DictionaryEntries getDictionary(DictionaryEntries dictionaryEntries, Name key) {
        Object o = getObject(dictionaryEntries, key);
        if (o instanceof DictionaryEntries) {
            return (DictionaryEntries) o;
        } else if (o instanceof List) {
            List v = (List) o;
            DictionaryEntries h1 = new DictionaryEntries();
            for (Object o1 : v) {
                if (o1 instanceof DictionaryEntries) {
                    h1.putAll((DictionaryEntries) o1);
                }
            }
            return h1;
        }
        return null;
    }

    public List getArray(DictionaryEntries dictionaryEntries, Name key) {
        Object o = getObject(dictionaryEntries, key);
        if (o instanceof List) {
            //noinspection unchecked
            return (List<Object>) o;
        }
        return null;
    }

    /**
     * Gets a rectangle specified by the key.  The rectangle is already
     * in the coordinate system of Java2D, and thus must be used carefully.
     *
     * @param dictionaryEntries the dictionary entries to look up the key in.
     * @param key               string value representing the dictionary key.
     * @return rectangle in Java2D coordinate system.
     */
    public Rectangle2D.Float getRectangle(DictionaryEntries dictionaryEntries, Name key) {
        List<Object> v = (List) getObject(dictionaryEntries, key);
        if (v != null) {
            return new PRectangle(getFloatList(v)).toJava2dCoordinates();
        }
        return null;
    }

    /**
     * Checks the given values for floats and resolves and References.
     *
     * @param values list of floats
     * @return list of floats
     */
    public List<Float> getFloatList(List<Object> values) {
        if (values != null) {
            float x1 = getFloatNumber(values.get(0));
            float y1 = getFloatNumber(values.get(1));

            float x2 = getFloatNumber(values.get(2));
            float y2 = getFloatNumber(values.get(3));

            return List.of(x1, y1, x2, y2);
        }
        return null;
    }

    private Float getFloatNumber(Object object) {
        if (object instanceof Number) {
            return ((Number) object).floatValue();
        } else if (object instanceof Reference) {
            return ((Number) getObject((Reference) object)).floatValue();
        } else {
            return null;
        }
    }

    /**
     * The Reference is to the Stream from which the ICC color space data
     * is to be parsed. So, without this method, we would be making and
     * initializing a new ICCBased object every time one was needed, since
     * the Reference is not for the ICCBased object itself.
     *
     * @param ref Reference to Stream containing ICC color space data
     * @return ICCBased color model object for the given reference
     */
    public ICCBased getICCBased(Reference ref) {
        ICCBased cs = null;

        SoftReference<ICCBased> csRef = lookupReference2ICCBased.get(ref);
        if (csRef != null) {
            cs = csRef.get();
        }

        if (cs == null) {
            Object obj = getObject(ref);
            if (obj instanceof Stream) {
                Stream stream = (Stream) obj;
                cs = new ICCBased(this, stream);
                lookupReference2ICCBased.put(ref, new SoftReference<>(cs));
            }
        }
        return cs;
    }

    public Resources getResources(DictionaryEntries dictionaryEntries, Name key) {
        if (dictionaryEntries == null)
            return null;
        Object ob = dictionaryEntries.get(key);
        if (ob == null)
            return null;
        else if (ob instanceof Resources)
            return (Resources) ob;
        else if (ob instanceof Reference) {
            Reference reference = (Reference) ob;
            return getResources(reference);
        } else if (ob instanceof DictionaryEntries) {
            DictionaryEntries ht = (DictionaryEntries) ob;
            Resources resources = new Resources(this, ht);
            dictionaryEntries.put(key, resources);
            return resources;
        } else {
            logger.log(Level.WARNING, () -> "Failed to get resource for key: " + key + " in " + dictionaryEntries);
        }
        return null;
    }

    public Resources getResources(Reference reference) {
        Object object = getObject(reference);
        if (object instanceof Resources) {
            return (Resources) object;
        } else if (object instanceof DictionaryEntries) {
            DictionaryEntries ht = (DictionaryEntries) object;
            Resources resources = new Resources(this, ht);
            addObject(resources, reference);
            return resources;
        } else if (object instanceof Dictionary) {
            // corner case: object is of an unexpected type,  grab the dictionary and try to continue.
            DictionaryEntries ht = ((Dictionary) object).getEntries();
            Resources resources = new Resources(this, ht);
            addObject(resources, reference);
            return resources;
        }
        return null;
    }

    /**
     * Adds a PDF object and its respective object reference to the library.
     *
     * @param object          PDF object to add.
     * @param objectReference PDF object reference object.
     */
    public void addObject(Object object, Reference objectReference) {
        objectStore.put(objectReference, new WeakReference<>(object));
    }

    /**
     * Removes an object from the library.
     *
     * @param objetReference object reference to remove to library
     */
    public void removeObject(Reference objetReference) {
        if (objetReference != null) {
            objectStore.remove(objetReference);
        }
    }

    /**
     * Gets the PDF object specified by the <code>key</code> in the dictionary
     * entries.  If the key value is a reference it is returned.
     *
     * @param dictionaryEntries the dictionary entries to look up the key in.
     * @param key               string value representing the dictionary key.
     * @return the Reference specified by the PDF key.  If the key is invalid
     * or does not reference a Reference object, null is returned.
     */
    public Reference getObjectReference(DictionaryEntries dictionaryEntries,
                                        Name key) {
        if (dictionaryEntries == null) {
            return null;
        }
        Object o = dictionaryEntries.get(key);
        if (o == null)
            return null;
        Reference currentRef = null;
        while ((o instanceof Reference)) {
            currentRef = (Reference) o;
            o = getObject(currentRef);
        }
        return currentRef;
    }

    /**
     * Indicates that document is encrypted using Adobe Standard Encryption.
     *
     * @return true if the document is encrypted, false otherwise.
     */
    public boolean isEncrypted() {
        return isEncrypted;
    }

    /**
     * Gets the document's security manger.
     *
     * @return document's security manager if the document is encrypted, null
     * otherwise.
     */
    public SecurityManager getSecurityManager() {
        return securityManager;
    }

    public void setSecurityManager(SecurityManager securityManager) {
        this.securityManager = securityManager;
    }

    public SignatureHandler getSignatureHandler() {
        return signatureHandler;
    }

    public SignatureManager getSignatureDictionaries() {
        return signatureManager;
    }

    /**
     * Set a documents permissions for a given certificate of signature, optional.
     * The permission should also be used with the encryption permissions if present
     * to configure the viewer permissions.
     *
     * @return permission object if present, otherwise null.
     */
    public Permissions getPermissions() {
        return permissions;
    }

    public void setPermissions(Permissions permissions) {
        this.permissions = permissions;
    }

    /**
     * Set the document is encrypted flag.
     *
     * @param flag true, if the document is encrypted; false, otherwise.
     */
    public void setEncrypted(boolean flag) {
        isEncrypted = flag;
    }

    /**
     * When we fail to load the required xref tables or streams that are
     * needed to access the objects in the PDF, then we simply go to the
     * beginning of the file and read in all the objects into memory,
     * which we call linear traversal.
     */
    public void setLinearTraversal() {
        isLinearTraversal = true;
    }

    /**
     * There are several implications from using linear traversal, which
     * affect how we parse the PDF objects, and maintain them in memory,
     * so those sections of code need to check this flag here.
     *
     * @return If PDF was parsed via linear traversal
     */
    public boolean isLinearTraversal() {
        return isLinearTraversal;
    }

    /**
     * Gets the document's catalog.
     *
     * @return document's catalog.
     */
    public Catalog getCatalog() {
        return catalog;
    }

    /**
     * Sets the document's catalog.  Normally only accessed by the document's parser.
     *
     * @param c document catalog object.
     */
    public void setCatalog(Catalog c) {
        catalog = c;
    }

    /**
     * The conversion DeviceCMYK colours, images and groups of this document go through: the profile of the
     * document's CMYK output intent when it has one (see {@link CmykColorConverter#fromOutputIntents(Library)}),
     * otherwise the default DeviceCMYK profile.
     *
     * @return the converter, or null when no profile could be loaded at all.
     */
    public CmykColorConverter getCmykColorConverter() {
        if (!cmykColorConverterResolved) {
            Catalog catalog = this.catalog;
            if (catalog == null) {
                // too early to read the output intents; don't remember the default
                return DeviceCMYK.getCmykColorConverter();
            }
            synchronized (cmykColorConverterLock) {
                if (!cmykColorConverterResolved) {
                    CmykColorConverter converter = CmykColorConverter.fromOutputIntents(this);
                    cmykColorConverter = converter != null ? converter : DeviceCMYK.getCmykColorConverter();
                    cmykColorConverterResolved = true;
                }
            }
        }
        return cmykColorConverter;
    }

    /**
     * Checks the Catalog for an interactive Forms dictionary and if found the resources object
     * is used for a font lookup.
     *
     * @param fontName font name to look for.
     * @return font, null otherwise.
     */
    public Font getInteractiveFormFont(String fontName) {
        InteractiveForm form = getCatalog().getInteractiveForm();
        if (form != null && form.getResources() != null) {
            Resources resources = form.getResources();
            return resources.getFont(new Name(fontName));
        }
        return null;
    }

    /**
     * Utility/demo functionality to clear all font and font descriptor
     * resources.  The library will re-fetch the font resources in question
     * when needed again.
     */
    public void disposeFontResources() {
        Set<Reference> test = objectStore.keySet();
        for (Reference ref : test) {
            java.lang.ref.Reference<Object> reference = objectStore.get(ref);
            Object tmp = reference != null ? reference.get() : null;
            if (tmp instanceof Font || tmp instanceof FontDescriptor) {
                objectStore.remove(ref);
            }
        }
    }

    public ImagePool getImagePool() {
        return imagePool;
    }

    public static void initializeThreadPool() {

        logger.log(Level.FINE, () -> "Starting icepdf Thread Pool: " + commonPoolThreads + " threads.");

        // the thread factory goes in the constructor: set afterwards, a task submitted in between
        // started a worker from the default (non-daemon) factory, which kept the JVM alive after
        // the last window closed.
        if (commonThreadPool == null || commonThreadPool.isShutdown()) {
            commonThreadPool = new ThreadPoolExecutor(
                    commonPoolThreads, commonPoolThreads, KEEP_ALIVE_TIME, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(), daemonThreadFactory("ICEpdf-thread-pool"));
        }

        logger.log(Level.FINE, () -> "Starting icepdf image proxy Pool: " + imagePoolThreads + " threads.");
        if (imageThreadPool == null || imageThreadPool.isShutdown()) {
            imageThreadPool = new ThreadPoolExecutor(
                    imagePoolThreads, imagePoolThreads, KEEP_ALIVE_TIME, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(), daemonThreadFactory("ICEpdf-thread-image-pool"));
        }
    }

    /** Daemon threads at normal priority, so an idle pool never keeps the JVM running. */
    private static java.util.concurrent.ThreadFactory daemonThreadFactory(String name) {
        return command -> {
            Thread newThread = new Thread(command);
            newThread.setName(name);
            newThread.setPriority(Thread.NORM_PRIORITY);
            newThread.setDaemon(true);
            return newThread;
        };
    }

    public static void shutdownThreadPool() {
        // do a little cleanup.
        // the pools are created on first use; there is nothing to stop before that.
        if (commonThreadPool != null) {
            commonThreadPool.purge();
            commonThreadPool.shutdownNow();
        }
        if (imageThreadPool != null) {
            imageThreadPool.purge();
            imageThreadPool.shutdownNow();
        }
    }

    /**
     * Resizes the common (page/thumbnail render) and image-decode thread pools at runtime, updating
     * both the recorded sizes and, if the pools have already been created, the live executors.
     * Intended for embedding applications that want to tune concurrency to their hardware or heap
     * without a JVM restart.  Sizes are floored at 1; there is no upper cap here as an explicit
     * runtime request is treated like an explicit override.
     *
     * @param common number of threads for the common render pool.
     * @param image  number of threads for the image-decode pool.
     */
    public static synchronized void setThreadPoolSizes(int common, int image) {
        commonPoolThreads = Math.max(1, common);
        imagePoolThreads = Math.max(1, image);
        resizePool(commonThreadPool, commonPoolThreads);
        resizePool(imageThreadPool, imagePoolThreads);
        logger.log(Level.FINE, () -> "Resized icepdf thread pools: common=" + commonPoolThreads
                + ", image=" + imagePoolThreads);
    }

    private static void resizePool(ThreadPoolExecutor pool, int size) {
        if (pool == null || pool.isShutdown()) {
            return;
        }
        // Core and max must stay consistent, and ThreadPoolExecutor rejects a transition where core
        // would exceed max (or max drop below core), so order the two calls by growth direction.
        if (size >= pool.getCorePoolSize()) {
            pool.setMaximumPoolSize(size);
            pool.setCorePoolSize(size);
        } else {
            pool.setCorePoolSize(size);
            pool.setMaximumPoolSize(size);
        }
    }

    public static void execute(Runnable runnable) {
        try {
            if (commonThreadPool == null || commonThreadPool.isShutdown()) {
                initializeThreadPool();
            }
            commonThreadPool.execute(runnable);
        } catch (RejectedExecutionException e) {
            logger.severe("icepdf Common Thread Pool was shutdown!");
        }
    }

    public static void executeImage(FutureTask<BufferedImage> callable) {
        try {
            if (imageThreadPool == null || imageThreadPool.isShutdown()) {
                initializeThreadPool();
            }
            imageThreadPool.execute(callable);
        } catch (RejectedExecutionException e) {
            logger.severe("icepdf Common Thread Pool was shutdown!");
        }
    }
}
