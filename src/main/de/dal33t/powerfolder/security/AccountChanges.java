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
 *
 */
package de.dal33t.powerfolder.security;

import de.dal33t.powerfolder.util.Reject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * PFS-6202: What one copy of an account read from the database and changed since - a store keeps only these changes
 * and takes over everything else as stored by now. Used only while holding the lock of the account.
 */
public final class AccountChanges {

    /** Told once the transaction of a store has ended. */
    @FunctionalInterface
    public interface Outcome {
        void ended(boolean committed);
    }

    private static final long MAX_WAIT_FOR_OTHER_STORE_MS = 10_000;

    private final Account account;
    /** The permissions, groups and login secrets as this copy read or stored them last, null before. */
    private List<Permission> loadedPermissions;
    private List<Group> loadedGroups;
    private String loadedPassword;
    private String loadedOTP;
    /**
     * The folders whose permission was set or revoked on this copy since, and how often: also set to what it was is the
     * last word, whatever another copy stored meanwhile.
     */
    private Map<String, Integer> changedFolders;
    /** The thread that stores this copy, until it knows the outcome. */
    private Thread storing;
    /** This copy was deleted: it is never stored again. */
    private boolean deleted;

    AccountChanges(Account account) {
        this.account = account;
    }

    void changed(Permission permission) {
        if (loadedPermissions != null && permission instanceof FolderPermission) {
            if (changedFolders == null) {
                changedFolders = new HashMap<>();
            }
            changedFolders.merge(target(permission), 1, Integer::sum);
        }
    }

    void loaded() {
        if (loadedPermissions == null) {
            loadedPermissions = nonNull(account.permissions);
            loadedGroups = nonNull(account.groups);
            loadedPassword = account.password;
            loadedOTP = account.otp;
        }
    }

    void otpStored() {
        loadedOTP = account.otp;
    }

    boolean isLoaded() {
        return loadedPermissions != null;
    }

    void deleted() {
        loadedPermissions = null;
        loadedGroups = null;
        changedFolders = null;
        deleted = true;
    }

    boolean isDeleted() {
        return deleted;
    }

    /**
     * Takes over the permissions and groups as stored by now and keeps only what this copy added or removed itself. The
     * permissions on one folder belong together: if this copy changed them, its own ones count. The same for the
     * password and the one time password - an old copy never makes a replaced or used one valid again. A copy that was
     * never loaded stays as it is.
     *
     * @param stored the account as stored now, {@code null} if it is new
     */
    Outcome mergeWithStored(Account stored) {
        awaitOtherStore();
        List<Permission> permissionsNow = stored != null ? nonNull(stored.permissions) : new ArrayList<>();
        List<Group> groupsNow = stored != null ? nonNull(stored.groups) : new ArrayList<>();
        Map<String, Integer> foldersStored = changedFolders();
        if (loadedPermissions != null) {
            account.permissions = new CopyOnWriteArrayList<>(withChanges(permissionsNow, account.permissions,
                loadedPermissions, foldersStored.keySet(), AccountChanges::target, Permission::getId));
            account.groups = new CopyOnWriteArrayList<>(
                withChanges(groupsNow, account.groups, loadedGroups, Set.of(), Group::getOID, Group::getOID));
            loadedPermissions = permissionsNow;
            loadedGroups = groupsNow;
            if (stored != null) {
                takeOverSecrets(stored);
            }
        }
        List<Permission> permissionsStored = new ArrayList<>(account.permissions);
        List<Group> groupsStored = new ArrayList<>(account.groups);
        String passwordStored = account.password;
        String otpStored = account.otp;
        return committed -> {
            synchronized (account) {
                if (committed) {
                    committed(permissionsNow, permissionsStored, groupsNow, groupsStored);
                    loadedPassword = passwordStored;
                    loadedOTP = otpStored;
                    if (changedFolders != null) {
                        // Not those changed again since
                        foldersStored.forEach(changedFolders::remove);
                    }
                }
                storing = null;
                account.notifyAll();
            }
        };
    }

    /**
     * Does to another copy what this one changed on its permissions and groups since it was loaded - and takes over the
     * others, as {@link #mergeWithStored(Account)}.
     *
     * @return to be told once the other copy is stored
     */
    Outcome applyTo(Account current) {
        Reject.ifFalse(isLoaded(), account + ": Not loaded, its changes are unknown");
        Outcome outcome = mergeWithStored(current);
        current.permissions = new CopyOnWriteArrayList<>(account.permissions);
        current.groups = new CopyOnWriteArrayList<>(account.groups);
        return outcome;
    }

    /**
     * Requests share one copy. The other store of it has ended for the database, or its row would still be locked - but
     * this copy may not know yet what it stored.
     */
    private void awaitOtherStore() {
        long end = System.currentTimeMillis() + MAX_WAIT_FOR_OTHER_STORE_MS;
        long remaining = MAX_WAIT_FOR_OTHER_STORE_MS;
        while (storing != null && storing != Thread.currentThread() && remaining > 0) {
            try {
                account.wait(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(account + ": Interrupted while waiting for another store", e);
            }
            remaining = end - System.currentTimeMillis();
        }
        storing = Thread.currentThread();
    }

    private void takeOverSecrets(Account stored) {
        if (Objects.equals(account.password, loadedPassword) && !Objects.equals(account.password, stored.password)) {
            account.password = stored.password;
            account.setPasswordChangeRequired(stored.isPasswordChangeRequired());
        }
        if (Objects.equals(account.otp, loadedOTP)) {
            account.otp = stored.otp;
        }
        loadedPassword = stored.password;
        loadedOTP = stored.otp;
    }

    /** Only the difference: a parallel store of this copy may have been committed first. */
    private void committed(List<Permission> permissionsBefore, List<Permission> permissionsStored,
        List<Group> groupsBefore, List<Group> groupsStored)
    {
        loadedPermissions = loadedPermissions == null ? permissionsStored
            : withChanges(loadedPermissions, permissionsStored, permissionsBefore, Set.of(), Permission::getId,
                Permission::getId);
        loadedGroups = loadedGroups == null ? groupsStored
            : withChanges(loadedGroups, groupsStored, groupsBefore, Set.of(), Group::getOID, Group::getOID);
        account.groups.forEach(Group::convertCollections);
    }

    private Map<String, Integer> changedFolders() {
        return changedFolders != null ? new HashMap<>(changedFolders) : Collections.emptyMap();
    }

    /** What a permission is about: the folder, or the permission itself. */
    private static String target(Permission permission) {
        return permission instanceof FolderPermission ? ((FolderPermission) permission).folder.id : permission.getId();
    }

    private static <T> List<T> nonNull(Collection<T> items) {
        List<T> list = new ArrayList<>(items);
        list.removeIf(Objects::isNull);
        return list;
    }

    /**
     * @param current where the changes are applied to
     * @param changed the items of the copy that was changed
     * @param before  these items before the change
     * @param touched the targets that were changed, also if back to what they were
     * @param target  the items of one target are taken over together
     */
    private static <T> List<T> withChanges(List<T> current, Collection<T> changed, List<T> before, Set<String> touched,
        Function<T, String> target, Function<T, String> id)
    {
        List<T> mine = nonNull(changed);
        Map<String, Set<String>> idsMine = new HashMap<>();
        Map<String, Set<String>> idsBefore = new HashMap<>();
        Map<String, T> mineById = new HashMap<>();
        for (T item : mine) {
            idsMine.computeIfAbsent(target.apply(item), t -> new HashSet<>()).add(id.apply(item));
            mineById.put(id.apply(item), item);
        }
        for (T item : before) {
            idsBefore.computeIfAbsent(target.apply(item), t -> new HashSet<>()).add(id.apply(item));
        }
        Predicate<T> isChanged = item -> touched.contains(target.apply(item))
            || !Objects.equals(idsMine.get(target.apply(item)), idsBefore.get(target.apply(item)));
        List<T> result = new ArrayList<>(current.size());
        Set<String> added = new HashSet<>();
        for (T item : current) {
            if (!isChanged.test(item) && added.add(id.apply(item))) {
                result.add(mineById.getOrDefault(id.apply(item), item));
            }
        }
        for (T item : mine) {
            if (isChanged.test(item) && added.add(id.apply(item))) {
                result.add(item);
            }
        }
        return result;
    }
}
