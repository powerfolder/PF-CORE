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

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InvalidClassException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectStreamClass;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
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

    // INT-1990: Bounds of a file opened by openFile against allocation and CPU bombs. Messages are not bound by them.
    // Nested hash sets double the CPU per level: 24 keeps a bomb below a second.
    static final long MAX_DEPTH = 24;
    static final long MAX_REFERENCES = 4_000_000;
    // Slack for arrays: block-data look-ahead and hash table rounding of small collections.
    static final long ARRAY_SLACK_BYTES = 64 * 1024;

    /**
     * INT-1990: The JDK classes of the data PowerFolder writes to its own files: boxed primitives, numbers, dates (also
     * those Hibernate loads), the collections of java.util and java.util.concurrent (not their subpackages), the locks
     * of a ConcurrentHashMap, atomic counters and the address of a MemberInfo. No reflection, no URL, no SignedObject
     * (INT-1880).
     */
    private static final Set<String> JDK_DATA_CLASSES = Set.of("java.lang.Object", "java.lang.Boolean",
        "java.lang.Byte", "java.lang.Character", "java.lang.Short", "java.lang.Integer", "java.lang.Long",
        "java.lang.Float", "java.lang.Double", "java.lang.Number", "java.lang.Enum", "java.lang.String", "java.util.",
        "java.util.concurrent.", "java.util.concurrent.locks.ReentrantLock",
        "java.util.concurrent.locks.AbstractQueuedSynchronizer", "java.util.concurrent.locks.AbstractOwnableSynchronizer",
        "java.util.concurrent.atomic.AtomicBoolean", "java.util.concurrent.atomic.AtomicInteger",
        "java.util.concurrent.atomic.AtomicLong", "java.math.BigDecimal",
        "java.math.BigInteger", "java.sql.Date", "java.sql.Time", "java.sql.Timestamp", "java.net.SocketAddress",
        "java.net.InetSocketAddress", "java.net.InetAddress", "java.net.Inet4Address", "java.net.Inet6Address");

    // INT-1990: a file sets its own bounds and allow-list (null for a message), see openFile
    private final long streamSize;
    private final long maxDepth;
    private final long maxReferences;
    private final Collection<String> allowedClasses;
    // INT-1990: depth of the outermost hash table being read, 0 outside of one
    private long hashTableDepth;
    // INT-1988: replaces each object as it is read, null for none
    private final UnaryOperator<Object> objectResolver;

    @Override
    protected Class<?> resolveClass(ObjectStreamClass desc)
        throws IOException, ClassNotFoundException
    {
        if (allowedClasses != null) {
            if (AntiSerializationVulnerability.isBlacklisted(desc.getName())
                || !isAllowed(desc.getName(), allowedClasses))
            {
                LOG.warning(desc.getName() + ": Refused deserialization, not a class of this file");
                throw new InvalidClassException("Unauthorized deserialization attempt", desc.getName());
            }
            return super.resolveClass(desc);
        }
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

    /** INT-1990: A file PowerFolder writes never holds a proxy. */
    @Override
    protected Class<?> resolveProxyClass(String[] interfaces) throws IOException, ClassNotFoundException {
        if (allowedClasses != null) {
            LOG.warning(String.join(", ", interfaces) + ": Refused deserialization of a proxy in a file");
            throw new InvalidClassException("Unauthorized deserialization attempt");
        }
        return super.resolveProxyClass(interfaces);
    }

    /**
     * INT-1990: Opens a file PowerFolder wrote itself in a place another member, user or node may write to as well - a
     * folder, its system directory, the maintenance folder. Only the given classes are read, nothing of the protocol
     * whitelist. The size of the file bounds stream, arrays and objects.
     *
     * @param allowedClasses
     *            the classes the file holds, e.g. from {@link #fileClasses}. A name ending with '.' allows the classes
     *            of its package (not of subpackages), a class allows its nested classes; arrays of allowed classes and
     *            primitives pass.
     * @return the stream, to close by the caller
     * @throws IOException
     *             if the file cannot be read or is no serialized stream
     */
    public static LookAheadObjectInputStream openFile(Path file, Collection<String> allowedClasses)
        throws IOException
    {
        return openFile(file, MAX_DEPTH, allowedClasses);
    }

    /**
     * INT-1990: {@link #openFile(Path, Collection)} for a file holding a tree deeper than the default bound.
     *
     * @param maxDepth
     *            the nesting the deepest legitimate file needs. The content of a hash table stays bound to the default
     *            depth: hashing nested collections doubles the CPU per level.
     */
    public static LookAheadObjectInputStream openFile(Path file, long maxDepth, Collection<String> allowedClasses)
        throws IOException
    {
        Reject.ifNull(allowedClasses, "Allowed classes");
        long size = Files.size(file);
        InputStream in = new BufferedInputStream(Files.newInputStream(file));
        try {
            // The file bounds itself. Each object takes at least a byte of it.
            return new LookAheadObjectInputStream(in, size, maxDepth, Math.max(MAX_REFERENCES, size), allowedClasses);
        } catch (IOException | RuntimeException e) {
            in.close();
            throw e;
        }
    }

    /**
     * INT-1990: The classes of a file of PowerFolder: the given ones plus the JDK data classes (boxed primitives,
     * numbers, dates, collections, atomic counters, socket addresses).
     */
    public static Set<String> fileClasses(String... classes) {
        Set<String> allowed = new HashSet<>(JDK_DATA_CLASSES);
        allowed.addAll(Arrays.asList(classes));
        return Collections.unmodifiableSet(allowed);
    }

    static boolean isAllowed(String className, Collection<String> allowedClasses) {
        String name = className;
        if (name.startsWith("[")) {
            name = name.substring(name.lastIndexOf('[') + 1);
            if (name.length() == 1) {
                return "BCDFIJSZ".indexOf(name.charAt(0)) >= 0;
            }
            if (!name.startsWith("L") || !name.endsWith(";")) {
                return false;
            }
            name = name.substring(1, name.length() - 1);
        }
        for (String allowed : allowedClasses) {
            if (allowed.endsWith(".") ? name.startsWith(allowed) && name.indexOf('.', allowed.length()) < 0
                : name.equals(allowed) || name.startsWith(allowed + '$'))
            {
                return true;
            }
        }
        return false;
    }

    public LookAheadObjectInputStream(InputStream in) throws IOException {
        super(in);
        this.streamSize = 0;
        this.maxDepth = 0;
        this.maxReferences = 0;
        this.allowedClasses = null;
        this.objectResolver = null;
    }

    /** INT-1990: A file with its own bounds and allow-list, see openFile. */
    private LookAheadObjectInputStream(InputStream in, long streamSize, long maxDepth, long maxReferences,
        Collection<String> allowedClasses) throws IOException
    {
        super(in);
        this.streamSize = streamSize;
        this.maxDepth = maxDepth;
        this.maxReferences = maxReferences;
        this.allowedClasses = allowedClasses;
        this.objectResolver = null;
        // A stream filter replaces the process-wide one: it is asked on everything the bounds leave undecided.
        ObjectInputFilter global = getObjectInputFilter();
        setObjectInputFilter(info -> {
            ObjectInputFilter.Status status = checkLimits(info);
            return status == ObjectInputFilter.Status.UNDECIDED && global != null ? global.checkInput(info) : status;
        });
    }

    /**
     * INT-1988: a message whose objects pass the resolver as soon as they are read.
     *
     * @param objectResolver
     *            sees every object of the stream as soon as it is read, wherever it sits (an argument, a field, an
     *            element of a collection), and returns the one to use instead. {@code null} keeps them.
     */
    public LookAheadObjectInputStream(InputStream in, UnaryOperator<Object> objectResolver) throws IOException {
        super(in);
        this.streamSize = 0;
        this.maxDepth = 0;
        this.maxReferences = 0;
        this.allowedClasses = null;
        this.objectResolver = objectResolver;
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
        // INT-1990: A hash table announces itself before its content, which lies deeper. Depth first: anything not
        // deeper than the table comes after it.
        if (hashTableDepth > 0 && info.depth() <= hashTableDepth) {
            hashTableDepth = 0;
        }
        if (hashTableDepth == 0) {
            hashTableDepth = hashTableDepth(info.serialClass(), info.depth());
        }
        if (info.depth() > maxDepth) {
            refusal = "nested deeper than " + maxDepth;
        } else if (hashTableDepth > 0 && info.depth() > hashTableDepth + MAX_DEPTH) {
            refusal = "nested deeper than " + MAX_DEPTH + " in a hash table";
        } else if (info.references() > maxReferences) {
            refusal = "more than " + maxReferences + " objects";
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

    // The depth of the hash table announcing itself, 0 for anything else: HashMap, HashSet, Hashtable and their
    // subclasses check an entry array at their own depth, ConcurrentHashMap reads its segments one level deeper.
    private static long hashTableDepth(Class<?> serialClass, long depth) {
        Class<?> type = serialClass != null ? serialClass.getComponentType() : null;
        if (type == Map.Entry.class) {
            return depth;
        } else if (type != null && "java.util.concurrent.ConcurrentHashMap$Segment".equals(type.getName())) {
            return depth - 1;
        }
        return 0;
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
