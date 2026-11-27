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
package de.dal33t.powerfolder.util.db;

import de.dal33t.powerfolder.disk.dao.FolderInfoDAO;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.FolderInfoFactory;
import de.dal33t.powerfolder.security.*;
import de.dal33t.powerfolder.util.StackDump;
import de.dal33t.powerfolder.util.StringUtils;
import de.dal33t.powerfolder.util.logging.Loggable;
import org.hibernate.HibernateException;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.hibernate.usertype.UserType;

import java.io.Serializable;
import java.lang.reflect.Field;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * @author <a href="mailto:krickl@powerfolder.com">Maximilian Krickl</a>
 */
public class PermissionUserType extends Loggable implements UserType {

    private static final int[] sqlTypes = {Types.VARCHAR};
    private static List<FolderInfoDAO> FOLDER_INFO_DAOS = new LinkedList<>();
    /**
     * Folder IDs of broken permission rows already reported at WARN. Hibernate re-reads the same row on every
     * account hydration, so repeats go to FINER. Bounded: cleared when full, which re-reports at most once per fill.
     */
    private static final Set<String> REPORTED_FOLDER_IDS = ConcurrentHashMap.newKeySet();
    private static final int MAX_REPORTED_FOLDER_IDS = 50_000;

    private static boolean firstReport(String folderId) {
        if (REPORTED_FOLDER_IDS.size() >= MAX_REPORTED_FOLDER_IDS) {
            REPORTED_FOLDER_IDS.clear();
        }
        return REPORTED_FOLDER_IDS.add(folderId);
    }

    public Object assemble(Serializable cached, Object owner)
        throws HibernateException
    {
        return cached;
    }

    public Object deepCopy(Object value) throws HibernateException {
        return value;
    }

    public Serializable disassemble(Object value) throws HibernateException {
        return (Serializable) value;
    }

    public boolean equals(Object x, Object y) throws HibernateException {
        if (x == y) {
            return true;
        }
        if (x == null || y == null) {
            return false;
        }
        return x.equals(y);
    }

    public int hashCode(Object x) throws HibernateException {
        return x.hashCode();
    }

    public boolean isMutable() {
        return false;
    }

    public Object nullSafeGet(ResultSet rs, String[] names,
        SharedSessionContractImplementor session, Object owner)
        throws HibernateException, SQLException
    {
        Permission p = null;
        String permissionID = rs.getString(names[0]);
        Exception outE = null;

        if (StringUtils.isBlank(permissionID)) {
            if (isFiner()) {
                logFiner("Permission ID is empty");
            }
            return null;
            // throw new IllegalStateException("Permission ID is empty");
        }
        // FolderPermissions (e. g. 4711_FP_FolderAdminPermission)
        else if (permissionID.contains(FolderPermission.ID_SEPARATOR)) {
            String[] idAndName = permissionID.split(FolderPermission.ID_SEPARATOR);
            String fiId = idAndName[0];
            String clazzName = idAndName[1];

            if (FOLDER_INFO_DAOS.isEmpty()) {
                throw new IllegalStateException("FolderInfoDAO not set! "
                    + "Maybe server is already shut down or not started?");
            }

            // get the associated FolderInfo
            FolderInfo fdInfo = null;
            for (FolderInfoDAO dao: FOLDER_INFO_DAOS) {
                fdInfo = dao.findByID(fiId);
                if (fdInfo != null) {
                    break;
                }
            }

            if (fdInfo == null) {
                if (firstReport(fiId)) {
                    logWarning("FolderInfo with ID " + fiId + " not found", new StackDump());
                } else if (isFiner()) {
                    logFiner("FolderInfo with ID " + fiId + " not found");
                }
                fdInfo = FolderInfoFactory.lookupInstance(fiId);
            } else if (!fdInfo.isLookupInstance()) {
                // /PF-1790: Remove all this later...
                if (fdInfo.intern().getVersion() > fdInfo.getVersion()) {
                    /* A row a version behind that says the SAME thing is not an event: every permission
                     * of every folder is hydrated, so one deletion or rename of a folder produces the
                     * line hundreds of times over. Only a copy that differs in CONTENT is worth reading
                     * about - the same distinction FolderInfoDAOsqlImpl#store draws. */
                    if (fdInfo.saysTheSameAs(fdInfo.intern())) {
                        logFine(fdInfo.intern() + ": Found newer version in memory, same content. In DB " + fdInfo);
                    } else {
                        logInfo(fdInfo.intern().toDetailString() + ": Found newer version in memory. In DB "
                            + fdInfo.toDetailString());
                    }
                    fdInfo = fdInfo.intern();
                } else if (fdInfo.intern().getVersion() < fdInfo.getVersion()) {
                    // INT-1988: the stored folder is newer than the pool (a rename on another node, its broadcast
                    // not here yet). A server only takes the pooled instance - so the pool takes the stored one.
                    fdInfo = fdInfo.intern(true);
                }
            } else if (firstReport(fdInfo.getId())) {
                logWarning(fdInfo + ": Found lookup instance in DB. Please correct this via SQL if the problem persists: "
                    + "UPDATE FolderInfo SET version = 0 WHERE version < 0;");
            } else if (isFiner()) {
                logFiner(fdInfo + ": Found lookup instance in DB");
            }

            if (StringUtils.isBlank(fdInfo.getName()) && isFiner()) {
                logFiner("Unknown folder with ID=" + fdInfo.getId());
            }

            // choose the right permission implementation
            if (clazzName.equals(FolderAdminPermission.class.getSimpleName())) {
                p = FolderPermission.admin(fdInfo);
            } else if (clazzName.equals(FolderOwnerPermission.class
                .getSimpleName()))
            {
                p = FolderPermission.owner(fdInfo);
            } else if (clazzName.equals(FolderReadPermission.class
                .getSimpleName()))
            {
                p = FolderPermission.read(fdInfo);
            } else if (clazzName.equals(FolderReadWritePermission.class
                .getSimpleName()))
            {
                p = FolderPermission.readWrite(fdInfo);
            }
        } else if (permissionID.contains(GroupAdminPermission.ID_SEPARATOR)) {
            // Split at the LAST separator: group OIDs may themselves end with "_GP"
            // (e.g. group "LRA_GP" -> "..._LRA_GP_GP_GroupAdminPermission"), which made
            // split() cut at the wrong place and drop the valid permission as unknown.
            int idx = permissionID.lastIndexOf(GroupAdminPermission.ID_SEPARATOR);
            String groupID = permissionID.substring(0, idx);
            String clazzName = permissionID.substring(idx + GroupAdminPermission.ID_SEPARATOR.length());

            if (clazzName.equals(GroupAdminPermission.class.getSimpleName())) {
                p = new GroupAdminPermission(groupID);
            }
        } else if (permissionID
            .contains(OrganizationAdminPermission.ID_SEPARATOR))
        {
            String[] idAndName = permissionID
                .split(OrganizationAdminPermission.ID_SEPARATOR);
            String organizationID = idAndName[0];
            String clazzName = idAndName[1];

            if (clazzName.equals(OrganizationAdminPermission.class
                .getSimpleName()))
            {
                p = new OrganizationAdminPermission(organizationID);
            }
        }
        // SingletonPermissions (e. g. ChangePreferencesPermission)
        else {
            // get class name
            String clazzName = SingletonPermission.PERMISSION_PACKAGE_PREFIX
                + permissionID;

            // choose/create the right permission implementation
            try {
                Class<?> permClass = Class.forName(clazzName);
                Object pObj;
                try {
                    Field iField = permClass.getField("INSTANCE");
                    pObj = iField.get(null);
                } catch (Exception e) {
                    // Try to construct
                    pObj = permClass.newInstance();
                }
                p = (Permission) pObj;
            } catch (Exception e) {
                outE = e;
                if (isFine()) {
                    /*
                    Prevent LazyInitializationException  illegal access to loading collection
                    at org.hibernate.collection.PersistentBag.size(PersistentBag.java:248)
                    at de.dal33t.powerfolder.security.Account.toString(Unknown Source)
                    at de.dal33t.powerfolder.util.db.PermissionUserType.nullSafeGet(Unknown Source)
                     */
                    String who;
                    if (owner instanceof Account) {
                        who = ((Account) owner).getUsername();
                    } else {
                        who = owner.toString();
                    }
                    logFine(who + ": Unable to resolve permission: " + permissionID + ". " + e, e);
                }
            }
        }

        if (p == null) {
            // This may happen on a downgrade.
            if (isWarning()) {
                 /*
                    Prevent LazyInitializationException  illegal access to loading collection
                    at org.hibernate.collection.PersistentBag.size(PersistentBag.java:248)
                    at de.dal33t.powerfolder.security.Account.toString(Unknown Source)
                    at de.dal33t.powerfolder.util.db.PermissionUserType.nullSafeGet(Unknown Source)
                     */
                String who;
                if (owner instanceof Account) {
                    who = ((Account) owner).getUsername();
                } else {
                    who = owner.toString();
                }
                logWarning(who + ": Unknown permission with ID: " + permissionID + ". " + outE);
            }
            return new UnknownPermission(permissionID);
        }

        return p;
    }

    public void nullSafeSet(PreparedStatement st, Object value, int index,
        SharedSessionContractImplementor session)
        throws HibernateException, SQLException
    {
        if (value == null) {
            st.setNull(index, Types.VARCHAR);
        } else {
            Permission p = (Permission) value;
            st.setString(index, p.getId());

            // FolderInfos must not be stored here. Done in DAOs.
            // if (p instanceof FolderPermission) {
            // FolderPermission fp = (FolderPermission) p;
            // FOLDER_INFO_DAO.store(fp.getFolder());
            // }
        }
    }

    public Object replace(Object original, Object target, Object owner)
        throws HibernateException
    {
        return original;
    }

    public Class<?> returnedClass() {
        return Permission.class;
    }

    public int[] sqlTypes() {
        return sqlTypes;
    }

    public static void setFolderInfoDAO(FolderInfoDAO fdao) {
        if (fdao == null) {
            FOLDER_INFO_DAOS.clear();
            return;
        }
        FOLDER_INFO_DAOS.add(0, fdao);
        if (FOLDER_INFO_DAOS.size() > 1) {
            Logger log = Logger.getLogger(PermissionUserType.class.getName());
            log.warning("FolderInfoDAO was already set! The reset should not happen!");
        }
    }
}

