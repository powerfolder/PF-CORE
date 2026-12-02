/*
 * Copyright 2026 EINBERG UG (haftungsbeschränkt). All rights reserved.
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
package de.dal33t.powerfolder;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

/**
 * INT-2000: The connection problems of one node warned about since its last completed handshake. Each condition at
 * WARNING once, then at FINE; at most {@link #MAX_CONDITIONS} capped conditions.
 */
final class ConnectionProblemWarnings {
    /** Capped conditions warned per node, FINE beyond */
    static final int MAX_CONDITIONS = 20;

    private final Set<String> warned = ConcurrentHashMap.newKeySet();
    private final AtomicInteger capped = new AtomicInteger();
    private final AtomicBoolean suppressed = new AtomicBoolean();
    private final Runnable firstSuppressed;

    /**
     * @param firstSuppressed
     *            warns once that further capped conditions are at FINE
     */
    ConnectionProblemWarnings(Runnable firstSuppressed) {
        this.firstSuppressed = firstSuppressed;
    }

    /**
     * Records the condition as warned.
     *
     * @param cap
     *            false for a security problem: every new condition is warned, not counted for the cap
     * @return WARNING the first time, FINE after that and beyond the cap.
     */
    Level next(String condition, boolean cap) {
        if (warned.contains(condition)) {
            return Level.FINE;
        }
        if (cap && capped.get() >= MAX_CONDITIONS) {
            if (suppressed.compareAndSet(false, true)) {
                firstSuppressed.run();
            }
            return Level.FINE;
        }
        if (!warned.add(condition)) {
            return Level.FINE;
        }
        if (cap) {
            capped.incrementAndGet();
        }
        return Level.WARNING;
    }
}
