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

package org.icepdf.core.util.parser.object;


import org.icepdf.core.pobjects.Name;
import org.icepdf.core.pobjects.ObjectStream;
import org.icepdf.core.pobjects.PObject;
import org.icepdf.core.pobjects.Reference;
import org.icepdf.core.pobjects.structure.CrossReference;
import org.icepdf.core.pobjects.structure.CrossReferenceCompressedEntry;
import org.icepdf.core.pobjects.structure.CrossReferenceEntry;
import org.icepdf.core.pobjects.structure.CrossReferenceUsedEntry;
import org.icepdf.core.pobjects.structure.exceptions.CrossReferenceStateException;
import org.icepdf.core.pobjects.structure.exceptions.ObjectStateException;
import org.icepdf.core.util.Library;

import java.io.IOException;

public class ObjectLoader {

    private final Library library;
    private final Parser parser;

    public ObjectLoader(Library library) {
        this.library = library;
        parser = new Parser(library);
    }

    public PObject loadObject(CrossReference crossReference, Reference reference, Name hint)
            throws ObjectStateException, CrossReferenceStateException, IOException {

        CrossReferenceEntry entry = crossReference.getEntry(reference);

        if (entry instanceof CrossReferenceUsedEntry) {
            CrossReferenceUsedEntry crossReferenceEntry = (CrossReferenceUsedEntry) entry;
            // parse the object
            int offset = crossReferenceEntry.getFilePositionOfObject();
            if (offset > 0) {
                // Parse on a duplicate of the shared file buffer; the backing bytes are read-only so any number
                // of threads can read concurrently without a lock, each with its own position/limit (GH-495).
                return parser.getPObject(library.getDocumentSource().getBuffer().duplicate(), offset);
            }
        } else if (entry instanceof CrossReferenceCompressedEntry) {
            CrossReferenceCompressedEntry compressedEntry = (CrossReferenceCompressedEntry) entry;
            Reference objectStreamRef = compressedEntry.getObjectNumberOfContainingObjectStream();
            ObjectStream objectStream = (ObjectStream) library.getObject(objectStreamRef);
            if (objectStream == null) {
                // the object stream couldn't be read: over a range source, its bytes may not have arrived, which
                // Library has logged; the object isn't cached as missing, so a later look tries again (GH-662)
                return null;
            }
            return objectStream.decompressObject(parser, compressedEntry.getIndexWithinObjectStream());
        }
        return null;
    }

    public synchronized int getObjectOffset(CrossReference crossReference, Reference reference)
            throws ObjectStateException, CrossReferenceStateException, IOException {

        CrossReferenceEntry entry = crossReference.getEntry(reference);

        if (entry instanceof CrossReferenceUsedEntry) {
            CrossReferenceUsedEntry crossReferenceEntry = (CrossReferenceUsedEntry) entry;
            // parse the object
            int offset = crossReferenceEntry.getFilePositionOfObject();
            return offset;
        } else if (entry instanceof CrossReferenceCompressedEntry) {
            throw new IllegalStateException("The cross reference compressed entry is not supported.");
        }
        return -1;
    }
}