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
 *
 */
package de.dal33t.powerfolder.util.delta;

import java.io.BufferedInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;

import de.dal33t.powerfolder.util.CountedInputStream;
import de.dal33t.powerfolder.util.ProgressListener;
import de.dal33t.powerfolder.util.Reject;

public class MatchResultWorker implements Callable<List<MatchInfo>> {
    private final FilePartsRecord record;
    private final Path inFile;
    private final ProgressListener progressListener;
    private final BooleanSupplier cancelled;

    /**
     * @param cancelled
     *            PFC-3660: stops the matching with an {@link InterruptedException} once it returns true. May be null.
     */
    public MatchResultWorker(FilePartsRecord record, Path inFile, ProgressListener obs, BooleanSupplier cancelled) {
        Reject.noNullElements(record, inFile);
        this.record = record;
        this.inFile = inFile;
        this.progressListener = obs;
        this.cancelled = cancelled;
    }

    public List<MatchInfo> call() throws Exception {
        CountedInputStream in = new CountedInputStream(new BufferedInputStream(Files.newInputStream(inFile)));
        PartInfoMatcher matcher = null;
        try {
            final long fsize = Files.size(inFile);

            matcher = new PartInfoMatcher(in, new RollingAdler32(record.getPartLength()),
                MessageDigest.getInstance("SHA-256"), record.getInfos(), cancelled);

            List<MatchInfo> matches = new LinkedList<MatchInfo>();
            MatchInfo match = null;
            while ((match = matcher.nextMatch()) != null) {
                if (progressListener != null) {
                    progressListener.progressReached(fsize > 0 ? (double) in
                        .getReadBytes()
                        / fsize : 1);
                }
                matches.add(match);
            }
            return matches;
        } finally {
            in.close();
            if (matcher != null) {
                matcher.close();
            }
        }
    }
}
