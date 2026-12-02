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

import com.google.protobuf.AbstractMessage;
import com.google.protobuf.InvalidProtocolBufferException;
import de.dal33t.powerfolder.Feature;
import de.dal33t.powerfolder.d2d.D2DObject;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.protocol.FolderInfoProto;
import de.dal33t.powerfolder.protocol.PermissionInfoProto;
import de.dal33t.powerfolder.protocol.PermissionTypeProto;
import de.dal33t.powerfolder.util.Reject;

import java.util.logging.Logger;

/**
 * A generic subclass for all permissions that are related to a certain folder.
 *
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc</a>
 * @version $Revision: 1.5 $
 */
public abstract class FolderPermission
  implements Permission, D2DObject
{
    private static final Logger LOG = Logger.getLogger(FolderPermission.class.getName());
    private static final long serialVersionUID = 100L;

    public static final String ID_SEPARATOR = "_FP_";
    public static final String PROPERTYNAME_FOLDER = "folder";

    protected FolderInfo folder;

    public FolderPermission() {
    }
    
    protected FolderPermission(FolderInfo foInfo) {
        Reject.ifNull(foInfo, "Folderinfo is null");
        folder = foInfo;
    }

    public abstract String getName();

    public abstract AccessMode getMode();

    /**
     * PFM-837: A permission keeps the folder as it was granted - a snapshot. A rename, a tag change or a move
     * (PFS-5926) puts a new instance into the pool, which this permission does not get to see - the folder is handed
     * out as the repository holds it now. A permission received from elsewhere may already carry a newer version than
     * the pool here (a client before the rename reached it): then that one counts - on a client only. INT-1988: a
     * server never takes the folder from a permission over the one it holds; there a newer version is a claim of a
     * peer ({@link Feature#TRUST_OWN_FOLDER_INFOS_ONLY}).
     *
     * @return the folder as it is now
     */
    public final FolderInfo getFolder() {
        if (folder == null) {
            return null;
        }
        FolderInfo held = folder.latest();
        if (held.getVersion() >= folder.getVersion() || Feature.TRUST_OWN_FOLDER_INFOS_ONLY.isEnabled()) {
            return held;
        }
        return folder;
    }

    @Override
    public String getId() {
        return folder.id + ID_SEPARATOR + getClass().getSimpleName();
    }

    @Override
    public int hashCode() {
        final int PRIME = 31;
        int result = 1;
        result = PRIME * result + getClass().hashCode();
        result = PRIME * result + ((folder == null) ? 0 : folder.hashCode());
        return result;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj)
            return true;
        if (obj == null)
            return false;
        if (getClass() != obj.getClass())
            return false;
        final FolderPermission other = (FolderPermission) obj;
        if (folder == null) {
            if (other.folder != null)
                return false;
        } else if (!folder.equals(other.folder))
            return false;
        return true;
    }

    public static FolderPermission get(FolderInfo foInfo, AccessMode mode) {
        if (AccessMode.READ.equals(mode)) {
            return read(foInfo);
        } else if (AccessMode.READ_WRITE.equals(mode)) {
            return readWrite(foInfo);
        } else if (AccessMode.ADMIN.equals(mode)) {
            return admin(foInfo);
        } else if (AccessMode.OWNER.equals(mode)) {
            return owner(foInfo);
        } else {
            // No access / null.
            return null;
        }
    }
    
    public static FolderDeletePermission delete(FolderInfo foInfo) {
        return new FolderDeletePermission(foInfo);
    }

    public static FolderReadPermission read(FolderInfo foInfo) {
        return new FolderReadPermission(foInfo);
    }

    public static FolderReadWritePermission readWrite(FolderInfo foInfo) {
        return new FolderReadWritePermission(foInfo);
    }

    public static FolderAdminPermission admin(FolderInfo foInfo) {
        return new FolderAdminPermission(foInfo);
    }

    public static FolderOwnerPermission owner(FolderInfo foInfo) {
        return new FolderOwnerPermission(foInfo);
    }

    /**
     * Returns the additional {@link FolderPermission} types that are implied by
     * this permission.
     * <p>
     * The permission's own class is <b>always</b> implied implicitly and must
     * therefore NOT be returned here.
     * <p>
     * Returning {@code null} or an empty array means that no additional
     * folder permissions are implied.
     *
     * @return an array of additional implied folder permission types,
     *         or {@code null} if none are implied
     */
    protected Class<? extends FolderPermission>[] getImpliedFolderPermissionTypes() {
        return null; // default: no additional implied folder permissions
    }

    /**
     * Checks whether the given folder permission type is allowed to be implied
     * by this permission.
     * <p>
     * Rules:
     * <ul>
     *   <li>The permission's own class is always allowed (self-implication).</li>
     *   <li>Additional allowed permission types are defined by
     *       {@link #getImpliedFolderPermissionTypes()}.</li>
     * </ul>
     *
     * @param otherPermission the target permission to check
     * @return {@code true} if the permission type is allowed to be implied
     */
    private boolean isAllowedFolderPermission(FolderPermission otherPermission) {

        // Self-implication is always allowed
        if (this.getClass().equals(otherPermission.getClass())) {
            return true;
        }

        Class<? extends FolderPermission>[] impliedTypes =
                getImpliedFolderPermissionTypes();

        // No additional implied permissions defined
        if (impliedTypes == null || impliedTypes.length == 0) {
            return false;
        }

        for (Class<? extends FolderPermission> clazz : impliedTypes) {
            if (clazz.isInstance(otherPermission)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Determines whether this permission implies another permission.
     * <p>
     * A folder permission implies another folder permission if:
     * <ul>
     *   <li>The target permission type is allowed
     *       (see {@link #getImpliedFolderPermissionTypes()}).</li>
     *   <li>Both permissions refer to the same top-level folder.</li>
     *   <li>The target folder is the same as, or located below, the source folder
     *       in the folder hierarchy.</li>
     *   <li>No subfolder with interrupted permission inheritance lies between the source folder
     *       (exclusive) and the target folder (inclusive).</li>
     * </ul>
     *
     * @param impliedPermission the permission to check
     * @return {@code true} if this permission implies the given permission
     */
    @Override
    public boolean implies(Permission impliedPermission) {
        return implies(impliedPermission, null);
    }

    /**
     * PFS-5966: {@link #implies(Permission)} with the interrupted subfolders of the target's tree given. The index
     * knows those of the trees mounted here only - a tree that is not is judged by its stored ones.
     *
     * @param barriers the interrupted subfolders of the target's tree, {@code null} for the ones the index knows
     */
    public boolean implies(Permission impliedPermission, FolderInfo[] barriers) {

        // Only folder permissions can be implied
        if (!(impliedPermission instanceof FolderPermission)) {
            return false;
        }

        FolderPermission otherPermission = (FolderPermission) impliedPermission;

        // Check whether the permission type is allowed
        if (!isAllowedFolderPermission(otherPermission)) {
            return false;
        }

        // PFS-5926: the location and the inheritance flag count as they are now (see getFolder()), which is what the
        // barriers below are compared against.
        FolderInfo thisFolder = getFolder();
        FolderInfo otherFolder = otherPermission.getFolder();

        // Respect explicit opt-out on target subfolders: a non-inheriting subfolder must not receive
        // permissions by INHERITANCE from an ancestor. This must NOT block a permission granted
        // DIRECTLY on that subfolder (thisFolder == otherFolder) - such an explicit permission still
        // implies its lower modes (e.g. owner/admin implies read on the same interrupted subfolder).
        if (otherFolder.isSubFolder() && !otherFolder.inheritsPermissions() && !thisFolder.equals(otherFolder)) {
            return false;
        }

        if (!isSameOrBelow(thisFolder, otherFolder)) {
            return false;
        }

        // PFS-5904: the interruption may also sit BETWEEN the two - an inheriting subfolder below an interrupted one
        // inherits from that one, not from the top folder. The innermost barrier enclosing the target decides: a
        // permission granted on it or below it reaches down, one granted above it does not.
        FolderInfo barrier = barriers != null
            ? FolderInfo.findEnclosingInterruptedSubFolder(otherFolder, null, barriers)
            : FolderInfo.findEnclosingInterruptedSubFolder(otherFolder, null);
        return barrier == null || isSameOrBelow(barrier, thisFolder);
    }

    /**
     * PFS-5966: whether a granted permission implies another, a folder permission judged against the given
     * interrupted subfolders - see {@link #implies(Permission, FolderInfo[])}.
     *
     * @param barriers the interrupted subfolders of the target's tree, {@code null} for the ones the index knows
     */
    static boolean grants(Permission granted, Permission implied, FolderInfo[] barriers) {
        return granted instanceof FolderPermission ? ((FolderPermission) granted).implies(implied, barriers)
            : granted.implies(implied);
    }

    /**
     * Checks whether the target folder is the same as, or hierarchically below,
     * the source folder.
     * <p>
     * Folder hierarchy rules:
     * <ul>
     *   <li>Permissions never cross top-level folders.</li>
     *   <li>A top-level folder applies to all its subfolders.</li>
     *   <li>Subfolder permissions never apply upwards.</li>
     *   <li>Hierarchy comparison is based on {@code topPath + folder name}.</li>
     * </ul>
     *
     * @param thisFolder  the source folder of the permission
     * @param otherFolder the target folder of the implied permission
     * @return {@code true} if {@code otherFolder} is the same as or below {@code thisFolder}
     */
    private boolean isSameOrBelow(FolderInfo thisFolder, FolderInfo otherFolder) {
        // Determine top-level folders
        FolderInfo thisTopFolder = thisFolder.isSubFolder() ? thisFolder.getTopFolder() : thisFolder;
        FolderInfo otherTopFolder = otherFolder.isSubFolder() ? otherFolder.getTopFolder() : otherFolder;

        // Different top-level folders -> no inheritance
        if (!thisTopFolder.equals(otherTopFolder)) {
            return false;
        }

        // Top-level folder applies to all subfolders
        if (thisFolder.isTopFolder()) {
            return true;
        }

        // Subfolder permissions never apply upwards
        if (otherFolder.isTopFolder()) {
            return false;
        }

        // Compare full paths (topPath + name)
        String thisFullPath = buildFullPath(thisFolder);
        String otherFullPath = buildFullPath(otherFolder);

        // Same folder or descendant folder
        return otherFullPath.equals(thisFullPath) || otherFullPath.startsWith(thisFullPath + '/');
    }

    /**
     * Builds the logical full path of a folder based on its top path and name.
     * <p>
     * The returned path is used exclusively for hierarchical comparison and does
     * not represent a filesystem path.
     *
     * @param folderInfo the folder to build the path for
     * @return the logical full path of the folder
     */
    private static String buildFullPath(FolderInfo folderInfo) {
        String topPath = folderInfo.getTopPath();
        String name = folderInfo.getName();

        if (topPath == null || topPath.isEmpty()) {
            return name;
        }
        return topPath + '/' + name;
    }

    @Override
    public String toString() {
        return getClass().getSimpleName() + " on " + getFolder();
    }

    /** initFromD2DMessage
     * Init from D2D message
     * @author Christoph Kappel <kappel@powerfolder.com>
     * @param  mesg  Message to use data from
     **/
    @Override
    public void initFromD2D(AbstractMessage mesg) {
        if(mesg instanceof PermissionInfoProto.PermissionInfo) {
            PermissionInfoProto.PermissionInfo proto = (PermissionInfoProto.PermissionInfo)mesg;
            if (proto.getObjectsList().size() == 1) {
                try {
                    // Objects can be any message so they need to be unpacked from com.google.protobuf.Any
                    com.google.protobuf.Any object = proto.getObjects(0);
                    String clazzName = object.getTypeUrl().split("/")[1];
                    if (clazzName.equals("FolderInfo")) {
                        FolderInfoProto.FolderInfo folderInfo = object.unpack(FolderInfoProto.FolderInfo.class);
                        this.folder = new FolderInfo(folderInfo);
                    }
                } catch (InvalidProtocolBufferException | NullPointerException e) {
                    LOG.severe("Cannot unpack message: " + e);
                }
            }
        }
    }

    /** toD2D
     * Convert to D2D message
     * @author Christoph Kappel <kappel@powerfolder.com>
     * @return Converted D2D message
     **/
    @Override
    public AbstractMessage toD2D() {
        PermissionInfoProto.PermissionInfo.Builder builder = PermissionInfoProto.PermissionInfo.newBuilder();
        builder.setClazzName("PermissionInfo");
        // Objects can be any message so they need to be packed to com.google.protobuf.Any
        builder.addObjects(com.google.protobuf.Any.pack(getFolder().toD2D()));
        // Set permission enum
        if (this instanceof FolderAdminPermission) {
            builder.setPermissionType(PermissionTypeProto.PermissionType.FOLDER_ADMIN);
        }
        else if (this instanceof FolderOwnerPermission) {
            builder.setPermissionType(PermissionTypeProto.PermissionType.FOLDER_OWNER);
        }
        else if (this instanceof FolderReadPermission) {
            builder.setPermissionType(PermissionTypeProto.PermissionType.FOLDER_READ);
        }
        else if (this instanceof FolderReadWritePermission) {
            builder.setPermissionType(PermissionTypeProto.PermissionType.FOLDER_READ_WRITE);
        }
        return builder.build();
    }

}
