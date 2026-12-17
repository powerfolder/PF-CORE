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
package de.dal33t.powerfolder.security;

import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PFS-6202: two copies of one account, each changed on its own. The one stored later takes over what is stored by then
 * and adds only its own changes.
 */
public class AccountChangesTest {

    private final FolderInfo one = FolderInfoFactory.newTopFolderForTest("One");
    private final FolderInfo two = FolderInfoFactory.newTopFolderForTest("Two");
    private final FolderInfo three = FolderInfoFactory.newTopFolderForTest("Three");

    @Test
    public void grantsAndRevocationsOfBothCopiesCount() {
        Account mine = loaded(FolderPermission.read(one), FolderPermission.read(two));
        mine.revokeAllFolderPermission(one);
        mine.grant(FolderPermission.owner(three));
        Account stored = copy(FolderPermission.read(one), AdminPermission.INSTANCE);

        mine.mergeWithStored(stored).accept(true);

        assertPermissions(mine, FolderPermission.owner(three), AdminPermission.INSTANCE);
    }

    /** A higher and a lower one, on both sides - never two permissions on one folder. */
    @Test
    public void theLastChangeOfAFolderCounts() {
        for (FolderPermission first : levels(one)) {
            for (FolderPermission last : levels(one)) {
                Account mine = loaded(FolderPermission.read(one));
                mine.revokeAllFolderPermission(one);
                mine.grant(last);
                mine.mergeWithStored(copy(first)).accept(true);
                assertPermissions(mine, last);

                Account unchanged = loaded(FolderPermission.read(one));
                unchanged.mergeWithStored(copy(first)).accept(true);
                assertPermissions(unchanged, first);
            }
        }
    }

    /** This copy does not know the permission it is asked to revoke - it goes all the same. */
    @Test
    public void aRevocationCountsForAPermissionGrantedSince() {
        Account mine = loaded(AdminPermission.INSTANCE);
        mine.revokeAllFolderPermission(one);
        mine.mergeWithStored(copy(FolderPermission.owner(one), AdminPermission.INSTANCE)).accept(true);
        assertPermissions(mine, AdminPermission.INSTANCE);

        // Told once, not with every later store
        mine.mergeWithStored(copy(FolderPermission.read(one))).accept(true);
        assertPermissions(mine, FolderPermission.read(one));
    }

    @Test
    public void revokingAllFoldersKeepsWhatWasGrantedSince() {
        Account mine = loaded(FolderPermission.read(one), FolderPermission.admin(two), AdminPermission.INSTANCE);
        mine.revokeAllFolderPermission();

        mine.mergeWithStored(copy(FolderPermission.read(one), FolderPermission.readWrite(two),
            FolderPermission.read(three))).accept(true);

        assertPermissions(mine, FolderPermission.read(three));
    }

    @Test
    public void groupsOfBothCopiesCount() {
        Group left = new Group("Left");
        Group joined = new Group("Joined");
        Group joinedElsewhere = new Group("Joined elsewhere");
        Group leftElsewhere = new Group("Left elsewhere");
        Account mine = copy();
        mine.addGroup(left, leftElsewhere);
        mine.markLoaded();
        mine.removeGroup(left);
        mine.addGroup(joined);
        Account stored = copy();
        stored.addGroup(left, joinedElsewhere);

        mine.mergeWithStored(stored).accept(true);

        assertEquals(Set.of(joined.getOID(), joinedElsewhere.getOID()),
            mine.getGroups().stream().map(Group::getOID).collect(Collectors.toSet()));
    }

    /** A change is only known as stored once it is committed - a rolled back one is stored by the next store. */
    @Test
    public void aRolledBackChangeIsStillOne() {
        Account mine = loaded();
        mine.grant(FolderPermission.read(one));
        mine.mergeWithStored(copy(FolderPermission.read(two))).accept(false);

        Consumer<Boolean> store = mine.mergeWithStored(copy(FolderPermission.read(two)));
        assertPermissions(mine, FolderPermission.read(one), FolderPermission.read(two));
        store.accept(true);

        mine.mergeWithStored(copy()).accept(true);
        assertPermissions(mine);
    }

    /** One copy, stored by two requests at once - the first one is told about its commit last. */
    @Test
    public void overlappingStoresOfOneCopy() {
        Account shared = loaded();
        shared.grant(FolderPermission.read(one));
        Consumer<Boolean> first = shared.mergeWithStored(copy());
        shared.grant(FolderPermission.read(two));
        Consumer<Boolean> second = shared.mergeWithStored(copy(FolderPermission.read(one)));
        second.accept(true);
        first.accept(true);
        assertPermissions(shared, FolderPermission.read(one), FolderPermission.read(two));

        // Revoked elsewhere: not granted again by this copy
        shared.mergeWithStored(copy()).accept(true);
        assertPermissions(shared);
    }

    /** An old copy never makes a replaced password or a used one time password valid again. */
    @Test
    public void passwordsOfBothCopiesCount() {
        Account mine = loaded();
        mine.setPasswordPlain("", "old");
        mine.generateAndSetOTP();
        mine.mergeWithStored(null).accept(true);
        Account stored = copy();
        stored.setPasswordPlain("", "new");
        stored.setPasswordChangeRequired(true);

        mine.mergeWithStored(stored).accept(true);
        assertEquals("new", mine.getPassword());
        assertTrue(mine.isPasswordChangeRequired());
        assertNull(mine.getOTP());

        mine.setPasswordPlain("", "mine");
        String otp = mine.generateAndSetOTP();
        mine.mergeWithStored(stored).accept(true);
        assertEquals("mine", mine.getPassword());
        assertEquals(otp, mine.getOTP());
    }

    /** Sent by a client or created here: its content is all there is to know. */
    @Test
    public void aCopyNeverLoadedStaysAsItIs() {
        Account mine = copy(FolderPermission.read(one));
        assertFalse(mine.isLoaded());
        mine.mergeWithStored(copy(FolderPermission.read(two))).accept(true);
        assertPermissions(mine, FolderPermission.read(one));
        assertTrue(mine.isLoaded(), "Stored now");
    }

    private static FolderPermission[] levels(FolderInfo folderInfo) {
        return new FolderPermission[] {FolderPermission.read(folderInfo), FolderPermission.readWrite(folderInfo),
            FolderPermission.admin(folderInfo), FolderPermission.owner(folderInfo)};
    }

    private static Account loaded(Permission... permissions) {
        Account account = copy(permissions);
        account.markLoaded();
        return account;
    }

    private static Account copy(Permission... permissions) {
        Account account = new Account("PFS-6202");
        account.grant(permissions);
        return account;
    }

    private static void assertPermissions(Account account, Permission... expected) {
        Collection<Permission> permissions = account.getPermissions();
        assertEquals(expected.length, permissions.size(), permissions.toString());
        assertEquals(Set.of(expected), Set.copyOf(permissions));
    }
}
