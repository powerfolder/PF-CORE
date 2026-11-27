/*
 * Copyright 2004 - 2024 Christian Sprajc. All rights reserved.
 * Copyright 2024 - 2026 EINBERG UG (haftungsbeschränkt). All rights reserved.
 *
 * This file is part of PowerFolder.
 *
 * PowerFolder is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation.
 *
 * PowerFolder is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with PowerFolder. If not, see <http://www.gnu.org/licenses/>.
 */
package de.dal33t.powerfolder.util;

import java.io.IOException;
import java.io.InputStream;
import java.io.InvalidClassException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectStreamClass;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * PFC-2874: Look-ahead Java deserialization:
 * http://www.ibm.com/developerworks/library/se-lookahead/
 * 
 * @author sprajc
 */
public class LookAheadObjectInputStream extends ObjectInputStream {
    private static final Logger LOG = Logger
        .getLogger(LookAheadObjectInputStream.class.getName());

    // INT-1851: Bounds against allocation and CPU bombs. Legit messages stay far below (depth about 10).
    static final long MAX_STREAM_BYTES = 64L * 1024 * 1024;
    // Nested hash sets double the CPU per level: 24 keeps a bomb below a second. JVM option to raise it if ever needed.
    static final long MAX_DEPTH = Long.getLong("powerfolder.deserialization.maxdepth", 24);
    static final long MAX_REFERENCES = 4_000_000;
    // Slack for arrays: block-data look-ahead and hash table rounding of small collections.
    static final long ARRAY_SLACK_BYTES = 64 * 1024;

    private final long streamSize;
    private final UnaryOperator<Object> objectResolver;

    @Override
    protected Class<?> resolveClass(ObjectStreamClass desc)
        throws IOException, ClassNotFoundException
    {
        if (AntiSerializationVulnerability.isBlacklisted(desc.getName())) {
            LOG.log(Level.WARNING,
                "Unauthorized deserialization attempt: " + desc.getName());
            throw new InvalidClassException(
                "Unauthorized deserialization attempt", desc.getName());
        }
        if (!AntiSerializationVulnerability.isWhitelisted(desc.getName())) {
            LOG.log(Level.WARNING,
                "Unauthorized deserialization attempt: " + desc.getName());
            LOG.log(Level.FINE,
                    "Unauthorized deserialization attempt: " + desc.getName(), new StackDump());
            throw new InvalidClassException(
                "Unauthorized deserialization attempt", desc.getName());
        }
        return super.resolveClass(desc);
    }

    public LookAheadObjectInputStream(InputStream in) throws IOException {
        this(in, MAX_STREAM_BYTES);
    }

    /**
     * @param streamSize
     *            the bytes the stream holds at most. Arrays and collections must fit into the rest of it.
     */
    public LookAheadObjectInputStream(InputStream in, long streamSize) throws IOException {
        this(in, streamSize, null);
    }

    /**
     * @param objectResolver
     *            INT-1988: sees every object of the stream as soon as it is read, wherever it sits (an argument, a
     *            field, an element of a collection), and returns the one to use instead. {@code null} keeps them.
     */
    public LookAheadObjectInputStream(InputStream in, long streamSize, UnaryOperator<Object> objectResolver)
        throws IOException
    {
        super(in);
        this.streamSize = Math.min(streamSize, MAX_STREAM_BYTES);
        this.objectResolver = objectResolver;
        ObjectInputFilter global = getObjectInputFilter();
        ObjectInputFilter limits = this::checkLimits;
        setObjectInputFilter(global == null ? limits : ObjectInputFilter.merge(limits, global));
        if (objectResolver != null) {
            enableResolveObject(true);
        }
    }

    /**
     * INT-1988: runs for each object as soon as it is read - before the object holding it gets it, so a FileInfo
     * already sees a replaced FolderInfo in its readObject. A back-reference gets the replacement as well.
     */
    @Override
    protected Object resolveObject(Object obj) {
        return objectResolver != null ? objectResolver.apply(obj) : obj;
    }

    private ObjectInputFilter.Status checkLimits(ObjectInputFilter.FilterInfo info) {
        String refusal = null;
        if (info.depth() > MAX_DEPTH) {
            refusal = "nested deeper than " + MAX_DEPTH;
        } else if (info.references() > MAX_REFERENCES) {
            refusal = "more than " + MAX_REFERENCES + " objects";
        } else if (info.streamBytes() > streamSize) {
            refusal = "more than " + streamSize + " bytes";
        } else if (info.arrayLength() > 0) {
            // Each element takes at least its size in the stream (references one byte), so it must fit the rest.
            long remaining = streamSize - info.streamBytes();
            long elementBytes = elementBytes(info.serialClass());
            if (info.arrayLength() * elementBytes > remaining + ARRAY_SLACK_BYTES) {
                refusal = "array of " + info.arrayLength() + " elements exceeds the remaining " + remaining
                    + " bytes";
            }
        }
        if (refusal == null) {
            return ObjectInputFilter.Status.UNDECIDED;
        }
        Class<?> serialClass = info.serialClass();
        LOG.warning((serialClass != null ? serialClass.getName() : "Stream") + ": Refused deserialization, "
            + refusal);
        return ObjectInputFilter.Status.REJECTED;
    }

    private static long elementBytes(Class<?> arrayClass) {
        Class<?> type = arrayClass != null ? arrayClass.getComponentType() : null;
        if (type == long.class || type == double.class) {
            return 8;
        } else if (type == int.class || type == float.class) {
            return 4;
        } else if (type == short.class || type == char.class) {
            return 2;
        }
        return 1;
    }
}
