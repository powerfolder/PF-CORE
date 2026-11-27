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
package de.dal33t.powerfolder.light;

import de.dal33t.powerfolder.Feature;
import de.dal33t.powerfolder.message.clientserver.RemoteMethodCallRequest;
import de.dal33t.powerfolder.security.FolderPermission;
import de.dal33t.powerfolder.security.Permission;
import de.dal33t.powerfolder.util.ByteSerializer;
import de.dal33t.powerfolder.util.IdGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InvalidObjectException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * INT-1988: a FolderInfo received from a peer names a folder - its top folder, location, version and inheritance flag
 * are claims. A server ({@link Feature#TRUST_OWN_FOLDER_INFOS_ONLY}) never judges a permission by them and never pools them;
 * the receiver of a remote call replaces every FolderInfo in the arguments by its own instance.
 */
public class ReceivedFolderInfoTest {

    private boolean heldOnlyBefore;
    private boolean interruptionBefore;
    private String run;

    @BeforeEach
    void setUp() {
        heldOnlyBefore = Feature.TRUST_OWN_FOLDER_INFOS_ONLY.isEnabled();
        interruptionBefore = Feature.FOLDER_PERMISSION_INHERITANCE_INTERRUPTION.isEnabled();
        Feature.TRUST_OWN_FOLDER_INFOS_ONLY.disable();
        run = IdGenerator.makeId();
    }

    @AfterEach
    void tearDown() {
        // Both flags are process-wide - leave them as found
        restore(Feature.TRUST_OWN_FOLDER_INFOS_ONLY, heldOnlyBefore);
        restore(Feature.FOLDER_PERMISSION_INHERITANCE_INTERRUPTION, interruptionBefore);
    }

    /** Another account's folder, claimed as a subfolder of the caller's own one with a higher version. */
    @Test
    public void forgedTopFolderAndVersionGiveNoRightOnAServer() {
        FolderInfo own = FolderInfoFactory.newTopFolderForTest("Own", "RCV-OWN-" + run).intern();
        FolderInfo other = FolderInfoFactory.newTopFolderForTest("Other", "RCV-OTHER-" + run).intern();
        FolderInfo forged = new FolderInfo(other.getName(), other.getId(), other.getVersion() + 999,
            FileInfoFactory.lookupDirectory(own, "inside"));
        assertEquals(own, forged.getTopFolder(), "Claims to lie in the caller's own folder");
        Permission ownerOfOwn = FolderPermission.owner(own);

        // A client takes a newer received version (PFM-837) - exactly what the forged copy relied on
        assertSame(forged, FolderPermission.admin(forged).getFolder());
        assertTrue(ownerOfOwn.implies(FolderPermission.admin(forged)));

        Feature.TRUST_OWN_FOLDER_INFOS_ONLY.enable();
        assertSame(other, FolderPermission.admin(forged).getFolder(), "A server judges the folder it holds");
        assertFalse(ownerOfOwn.implies(FolderPermission.admin(forged)));
        assertFalse(ownerOfOwn.implies(FolderPermission.read(forged)));
    }

    /** The server's inheritance flag decides - in both directions. */
    @Test
    public void forgedInheritanceFlagCountsAsHeldOnAServer() {
        Feature.FOLDER_PERMISSION_INHERITANCE_INTERRUPTION.enable();
        FolderInfo top = FolderInfoFactory.newTopFolderForTest("Top", "RCV-TOP-" + run).intern();
        FolderInfo sub = FolderInfoFactory.newFolder(FileInfoFactory.lookupDirectory(top, "sub"));
        FolderInfo interrupted = FolderInfoFactory.changeInheritsPermissions(sub, false);
        FolderInfo claimsInherits = new FolderInfo(interrupted.getName(), interrupted.getId(),
            interrupted.getVersion() + 5, interrupted.getParent(), null, true);
        Permission topAdmin = FolderPermission.admin(top);

        assertTrue(topAdmin.implies(FolderPermission.read(claimsInherits)), "A client takes the newer claim");
        Feature.TRUST_OWN_FOLDER_INFOS_ONLY.enable();
        assertFalse(topAdmin.implies(FolderPermission.read(claimsInherits)), "Interrupted as held here");

        FolderInfo inheriting = FolderInfoFactory.changeInheritsPermissions(interrupted, true);
        FolderInfo claimsInterrupted = new FolderInfo(inheriting.getName(), inheriting.getId(),
            inheriting.getVersion() + 5, inheriting.getParent(), null, false);
        assertTrue(topAdmin.implies(FolderPermission.read(claimsInterrupted)), "Inheriting as held here");
    }

    /** FileInfo.readObject interned the folder of a received file - an unknown folder became the pooled one. */
    @Test
    public void receivedFolderInfoNeverEntersThePoolOnAServer() throws Exception {
        FolderInfo own = FolderInfoFactory.newTopFolderForTest("Own", "RCV-OWN-" + run);
        String id = "RCV-UNPOOLED-" + run;
        FolderInfo claim = new FolderInfo("Claim", id, 7, FileInfoFactory.lookupDirectory(own, "claim"));
        byte[] bytes = ByteSerializer.serializeStatic(FileInfoFactory.lookupInstance(claim, "a.txt"), false);
        FolderInfo lookup = FolderInfoFactory.lookupInstance(id);
        assertSame(lookup, lookup.latest(), "Nothing pooled before");

        Feature.TRUST_OWN_FOLDER_INFOS_ONLY.enable();
        ByteSerializer.deserializeStatic(bytes, false);
        assertSame(lookup, lookup.latest(), "A server does not pool what a peer sent");

        Feature.TRUST_OWN_FOLDER_INFOS_ONLY.disable();
        FileInfo onClient = (FileInfo) ByteSerializer.deserializeStatic(bytes, false);
        assertSame(onClient.getFolderInfo(), lookup.latest(), "A client still pools it");
    }

    /** The resolver sees every FolderInfo: argument, field, permission, array, top folder, back-reference. */
    @Test
    public void resolverReplacesEveryFolderInfoInTheGraph() throws Exception {
        FolderInfo held = FolderInfoFactory.newTopFolderForTest("Held", "RCV-HELD-" + run).intern();
        FolderInfo claimed = new FolderInfo("Claimed", held.getId(), held.getVersion() + 100, null);
        FolderInfo sub = new FolderInfo("sub", "RCV-SUB-" + run, 0, FileInfoFactory.lookupDirectory(claimed, "sub"));
        ArrayList<Object> graph = new ArrayList<>();
        graph.add(claimed);
        graph.add(FileInfoFactory.lookupInstance(claimed, "a.txt"));
        graph.add(FolderPermission.read(claimed));
        graph.add(new FolderInfo[]{claimed});
        graph.add(sub);
        graph.add(claimed);
        byte[] bytes = ByteSerializer.serializeStatic(graph, false);

        List<Object> asked = new ArrayList<>();
        List<?> read = (List<?>) ByteSerializer.deserializeStatic(bytes, false, o -> {
            if (o instanceof FolderInfo && held.equals(o)) {
                asked.add(o);
                return held;
            }
            return o;
        });

        assertSame(held, read.get(0), "Argument");
        assertSame(held, ((FileInfo) read.get(1)).getFolderInfo(), "Field of a FileInfo");
        assertSame(held, ((FolderPermission) read.get(2)).getFolder(), "Folder of a permission");
        assertSame(held, ((FolderInfo[]) read.get(3))[0], "Element of an array");
        assertSame(held, ((FolderInfo) read.get(4)).getTopFolder(), "Top folder of a subfolder");
        assertSame(held, read.get(5), "Back-reference");
        assertEquals(1, asked.size(), "One object in the stream, resolved once");
    }

    /** Arguments without their serialized form cannot be resolved - refused; serialized ones are resolved. */
    @Test
    public void remoteCallArgumentsAreReadOnlyResolved() throws Exception {
        FolderInfo held = FolderInfoFactory.newTopFolderForTest("Held", "RCV-HELD-" + run).intern();
        FolderInfo claimed = new FolderInfo("Claimed", held.getId(), held.getVersion() + 100, null);
        Method method = Object.class.getMethod("equals", Object.class);

        RemoteMethodCallRequest raw = new RemoteMethodCallRequest("service", method, claimed);
        assertThrows(InvalidObjectException.class, () -> raw.getArgs(f -> held));

        RemoteMethodCallRequest serialized = new RemoteMethodCallRequest("service", method, claimed)
            .toSerzializedForm();
        assertSame(held, serialized.getArgs(f -> held)[0]);
    }

    private static void restore(Feature feature, boolean enabled) {
        if (enabled) {
            feature.enable();
        } else {
            feature.disable();
        }
    }
}
