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
package de.dal33t.powerfolder.disk;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.message.clientserver.AccountDetails;
import de.dal33t.powerfolder.security.Account;
import de.dal33t.powerfolder.security.FolderPermission;
import de.dal33t.powerfolder.util.test.ControllerTestCase;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * PFC-3669: the auto-setup of a subfolder whose top folder is mounted here made a directory in the base directory,
 * the mount put the subfolder into the top folder, and the empty directory stayed behind - after a rename of the
 * subfolder it was set up as a new top folder of the old name.
 */
public class AutoSetupSubFolderTest extends ControllerTestCase {

    @BeforeEach
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        setupTestFolder(SyncProfile.HOST_FILES);
    }

    /** The account lists the subfolder before its top folder: both are set up, the subfolder inside the top folder. */
    @Test
    public void testTheAutoSetupPutsASubFolderIntoItsTopFolder() throws Exception {
        ConfigurationEntry.AUTO_SETUP_ACCOUNT_FOLDERS.setValue(getController(), true);
        FolderInfo top = FolderInfoFactory.newTopFolderForTest("T3");
        FolderInfo sub = FolderInfoFactory.newFolder(FileInfoFactory.lookupDirectory(top, "area/X"));
        Account account = newAccount("auto-setup");
        // Never the owner of a subfolder - and so never asked for an owner name: it goes into its top folder
        account.grant(FolderPermission.readWrite(sub));
        account.grant(FolderPermission.owner(top));
        assertEquals(List.of(sub, top), List.copyOf(account.getFolders()), "Precondition: the subfolder first");
        FolderRepository repository = getController().getFolderRepository();

        repository.createLocalFolders(new AccountDetails(account, 0, 0, false));

        Folder topFolder = repository.getFolder(top);
        Folder subFolder = repository.getFolder(sub);
        assertNotNull(topFolder, "The top folder is set up");
        assertNotNull(subFolder, "...and the subfolder");
        assertEquals(topFolder.getLocalBase().resolve("area/X").toAbsolutePath().normalize(),
            subFolder.getLocalBase().toAbsolutePath().normalize(), "The subfolder at its place in the top folder");
        assertFalse(Files.exists(repository.getFoldersBasedir().resolve("X")), "Nothing in the base dir");
    }

    @Test
    public void testASubFolderIsSetUpAtItsLocation() {
        FolderInfo sub = FolderInfoFactory.newFolder(FileInfoFactory.lookupDirectory(getFolder().getInfo(), "area/X"));

        assertEquals(getFolder().getLocalBase().resolve("area/X").toAbsolutePath().normalize(),
            getController().getFolderRepository().autoSetupBase(sub), "In its top folder, not in the base dir");
    }

    @Test
    public void testATopFolderHasNoPlaceInATopFolder() {
        assertNull(getController().getFolderRepository().autoSetupBase(FolderInfoFactory.newTopFolderForTest("Y")));
    }

    @Test
    public void testASubFolderOfATopFolderNotMountedHasNoPlaceYet() {
        FolderInfo otherTop = FolderInfoFactory.newTopFolderForTest("other");
        FolderInfo sub = FolderInfoFactory.newFolder(FileInfoFactory.lookupDirectory(otherTop, "Z"));

        assertNull(getController().getFolderRepository().autoSetupBase(sub));
    }

    /** The location comes from the server - one that is not a plain place in the top folder is none. */
    @Test
    public void testALocationInTheSystemDirectoryIsNoPlace() {
        FolderInfo sub = FolderInfoFactory.newFolder(FileInfoFactory.lookupDirectory(getFolder().getInfo(),
            ".PowerFolder/out"));

        assertNull(getController().getFolderRepository().autoSetupBase(sub));
    }

    @Test
    public void testTopFoldersComeFirst() {
        FolderInfo top = FolderInfoFactory.newTopFolderForTest("T2");
        FolderInfo deep = FolderInfoFactory.newFolder(FileInfoFactory.lookupDirectory(top, "area/S"));
        FolderInfo shallow = FolderInfoFactory.newFolder(FileInfoFactory.lookupDirectory(top, "R"));

        assertEquals(List.of(top, shallow, deep), FolderRepository.autoSetupOrder(List.of(deep, shallow, top)));
    }

    private static Account newAccount(String username) throws Exception {
        Constructor<Account> constructor = Account.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        Account account = constructor.newInstance();
        account.setUsername(username);
        return account;
    }
}
