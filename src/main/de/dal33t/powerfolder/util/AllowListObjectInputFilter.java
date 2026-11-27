/*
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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InvalidObjectException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * INT-1991: Reads a serialized stream received from a server outside the message protocol (e.g. over HTTP): only the
 * allowed classes, a bounded size and a flat nesting. Anything else is refused before it is instantiated. The JVM-wide
 * filter ({@code jdk.serialFilter}) still applies.
 * <p>
 * Self-contained (plain Java 9 {@link ObjectInputFilter}) and stricter than the prefix list of
 * {@link LookAheadObjectInputStream}: an exact list of classes, for streams with a known content.
 */
public final class AllowListObjectInputFilter implements ObjectInputFilter {
    /**
     * The default bound of a stream received from a server.
     */
    public static final int MAX_BYTES = 1024 * 1024;
    private static final Logger LOG = Logger.getLogger(AllowListObjectInputFilter.class.getName());
    private static final long MAX_DEPTH = 10;

    private final String source;
    private final Set<String> allowedClasses;
    private final long contentBytes;

    private AllowListObjectInputFilter(String source, Set<String> allowedClasses, long contentBytes) {
        this.source = source;
        this.allowedClasses = allowedClasses;
        this.contentBytes = contentBytes;
    }

    /**
     * Reads and closes {@code in} and returns a stream over its content that deserializes only the allowed classes.
     *
     * @param source
     *            where the stream comes from, for the log
     * @param maxBytes
     *            the size the content may have at most, a longer one is refused
     * @param allowedClasses
     *            the names of the classes the content may hold, arrays of them and of primitives pass
     * @throws IOException
     *             if {@code in} cannot be read or holds more than {@code maxBytes}
     */
    public static ObjectInputStream open(InputStream in, String source, int maxBytes, Set<String> allowedClasses)
        throws IOException
    {
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        try {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                content.write(buffer, 0, read);
                if (content.size() > maxBytes) {
                    LOG.warning(source + ": Refused deserialization, more than " + maxBytes + " bytes");
                    throw new InvalidObjectException("Refused deserialization, more than " + maxBytes + " bytes");
                }
            }
        } finally {
            in.close();
        }
        ObjectInputStream oin = new ObjectInputStream(new ByteArrayInputStream(content.toByteArray()));
        oin.setObjectInputFilter(new AllowListObjectInputFilter(source, allowedClasses, content.size()));
        return oin;
    }

    /**
     * @return the union of the given class names
     */
    public static Set<String> classes(Collection<String> classes, String... moreClasses) {
        Set<String> union = new HashSet<>(classes);
        union.addAll(Arrays.asList(moreClasses));
        return Collections.unmodifiableSet(union);
    }

    @Override
    public Status checkInput(FilterInfo info) {
        Class<?> serialClass = info.serialClass();
        String refusal = null;
        ObjectInputFilter jvmFilter = Config.getSerialFilter();
        if (jvmFilter != null && jvmFilter.checkInput(info) == Status.REJECTED) {
            refusal = "refused by the JVM-wide filter";
        } else if (info.depth() > MAX_DEPTH) {
            refusal = "nested deeper than " + MAX_DEPTH;
        } else if (info.references() > contentBytes || info.arrayLength() > contentBytes) {
            // Each object and element takes at least a byte of the content.
            refusal = "more objects than bytes";
        } else if (serialClass != null && !isAllowed(serialClass)) {
            refusal = "class not allowed";
        }
        if (refusal == null) {
            return serialClass != null ? Status.ALLOWED : Status.UNDECIDED;
        }
        LOG.warning(source + ": Refused deserialization of " + (serialClass != null ? serialClass.getName() : "stream")
            + ", " + refusal);
        return Status.REJECTED;
    }

    private boolean isAllowed(Class<?> serialClass) {
        Class<?> type = serialClass;
        while (type.isArray()) {
            type = type.getComponentType();
        }
        // The JDK collections check the size of their table (Object[], Map.Entry[]) before reading the elements.
        boolean collectionTable = serialClass.isArray() && (type == Object.class || type == Map.Entry.class);
        return collectionTable || type.isPrimitive() || allowedClasses.contains(type.getName());
    }
}
