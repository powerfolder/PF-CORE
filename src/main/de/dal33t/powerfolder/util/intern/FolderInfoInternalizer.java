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
package de.dal33t.powerfolder.util.intern;

import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.util.StackDump;
import de.dal33t.powerfolder.util.StringUtils;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * To internalize {@link FolderInfo}s: one current instance per folder ID. PFS-6192: every permission check asks here, so
 * reading takes no lock.
 *
 * @author sprajc
 */
public class FolderInfoInternalizer implements Internalizer<FolderInfo> {
    /** Strong: an entry stays until restart, as before - a permission check must never depend on garbage collection. */
    private final ConcurrentMap<String, FolderInfo> instances = new ConcurrentHashMap<>();

    public FolderInfo intern(FolderInfo folderInfo) {
        if (folderInfo == null || folderInfo.getId() == null) {
            return folderInfo;
        }
        FolderInfo held = instances.get(folderInfo.getId());
        if (held != null) {
            return held;
        }
        if (folderInfo.isLookupInstance()) {
            Logger.getLogger(this.getClass().getName()).log(
                    Level.WARNING, folderInfo + ": Not internalizing lookup instance", new StackDump());
            return folderInfo;
        }
        if (StringUtils.isBlank(folderInfo.getName())) {
            return folderInfo;
        }
        held = instances.putIfAbsent(folderInfo.getId(), folderInfo);
        return held != null ? held : folderInfo;
    }

    /**
     * PFS-5926: the instance held for this folder, without putting one there.
     *
     * @return the held instance, or {@code foInfo} itself when none is held
     */
    public FolderInfo peek(FolderInfo foInfo) {
        if (foInfo == null || foInfo.getId() == null) {
            return foInfo;
        }
        return instances.getOrDefault(foInfo.getId(), foInfo);
    }

    public FolderInfo rename(FolderInfo foInfo) {
        if (foInfo == null || foInfo.getId() == null) {
            return foInfo;
        }
        if (foInfo.isLookupInstance()) {
            FolderInfo held = peek(foInfo);
            if (held == foInfo || !hasSameNameAndVersion(held, foInfo)) {
                Logger.getLogger(this.getClass().getName()).log(
                        Level.WARNING, foInfo + ": Renaming from lookup instance", new StackDump());
            }
            return held;
        }
        return instances.compute(foInfo.getId(),
            (id, held) -> held != null && hasSameNameAndVersion(held, foInfo) ? held : foInfo);
    }

    private static boolean hasSameNameAndVersion(FolderInfo held, FolderInfo foInfo) {
        return Objects.equals(held.getName(), foInfo.getName()) && held.getVersion() == foInfo.getVersion();
    }
}
