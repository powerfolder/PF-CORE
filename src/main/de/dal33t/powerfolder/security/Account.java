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
import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.d2d.D2DObject;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.light.AccountInfo;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.light.ServerInfo;
import de.dal33t.powerfolder.protocol.AccountInfoProto;
import de.dal33t.powerfolder.protocol.GroupInfoProto;
import de.dal33t.powerfolder.protocol.PermissionInfoProto;
import de.dal33t.powerfolder.util.*;
import de.dal33t.powerfolder.util.db.PermissionUserType;
import org.hibernate.annotations.Cache;
import org.hibernate.annotations.CascadeType;
import org.hibernate.annotations.*;
import org.json.JSONException;
import org.json.JSONObject;

import javax.persistence.Entity;
import javax.persistence.*;
import javax.persistence.Index;
import javax.persistence.Table;
import java.io.IOException;
import java.io.Serializable;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

import static de.dal33t.powerfolder.util.StringUtils.isBlank;
import static de.dal33t.powerfolder.util.StringUtils.isNotBlank;

/**
 * Domain class of an user account.
 *
 * @author Christian Sprajc
 * @version $Revision: 1.5 $
 */
@TypeDef(name = "permissionType", typeClass = PermissionUserType.class)
@Entity
@Table(indexes = {
    @Index(name = "IDX_USERNAME", columnList = Account.PROPERTYNAME_USERNAME),
    @Index(name = "IDX_AOTP", columnList = Account.PROPERTYNAME_OTP),
    @Index(name = "IDX_LDAPDN", columnList = Account.PROPERTYNAME_LDAPDN),
    @Index(name = "IDX_SHIB_PID", columnList = Account.PROPERTYNAME_SHIBBOLETH_PERSISTENT_ID),
    @Index(name = "IDX_ACC_FIRSTNAME", columnList = Account.PROPERTYNAME_FIRSTNAME),
    @Index(name = "IDX_ACC_SURNAME", columnList = Account.PROPERTYNAME_SURNAME),
    @Index(name = "IDX_ACC_ORG_ID", columnList = Account.PROPERTYNAME_ORGANIZATION_ID)
})
@Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
public class Account implements Serializable, D2DObject, Auditable {

    private static final Logger LOG = Logger.getLogger(Account.class.getName());
    private static final long serialVersionUID = 100L;

    // Properties
    public static final String PROPERTYNAME_OID = "oid";
    public static final String PROPERTYNAME_USERNAME = "username";
    public static final String PROPERTYNAME_PASSWORD = "password";
    public static final String PROPERTYNAME_OTP = "otp";
    public static final String PROPERTYNAME_LDAPDN = "ldapDN";
    public static final String PROPERTYNAME_SHIBBOLETH_PERSISTENT_ID = "shibbolethPersistentID";
    public static final String PROPERTYNAME_LANGUAGE = "language";
    public static final String PROPERTYNAME_PERMISSIONS = "permissions";
    public static final String PROPERTYNAME_REGISTER_DATE = "registerDate";
    public static final String PROPERTYNAME_ACTIVATED = "activated";
    public static final String PROPERTYNAME_LAST_LOGIN_DATE = "lastLoginDate";
    public static final String PROPERTYNAME_LAST_LOGIN_FROM = "lastLoginFrom";
    public static final String PROPERTYNAME_NEWSLETTER = "newsLetter";
    public static final String PROPERTYNAME_PRO_USER = "proUser";
    public static final String PROPERTYNAME_NOTES = "notes";
    public static final String PROPERTYNAME_SERVER = "server";
    public static final String PROPERTYNAME_BASE_PATH = "basePath";
    public static final String PROPERTYNAME_DEFAULT_SYNCHRONIZED_FOLDER = "defaultSynchronizedFolder";
    public static final String PROPERTYNAME_OS_SUBSCRIPTION = "osSubscription";
    public static final String PROPERTYNAME_LICENSE_KEY_FILES = "licenseKeyFiles";
    public static final String PROPERTYNAME_COMPUTERS = "computers";
    public static final String PROPERTYNAME_GROUPS = "groups";
    public static final String PROPERTYNAME_DISPLAYNAME = "displayName";
    public static final String PROPERTYNAME_FIRSTNAME = "firstname";
    public static final String PROPERTYNAME_SURNAME = "surname";
    public static final String PROPERTYNAME_TELEPHONE = "telephone";
    public static final String PROPERTYNAME_EMAILS = "emails";
    public static final String PROPERTYNAME_ORGANIZATION_ID = "organizationOID";
    public static final String PROPERTYNAME_AGREED_TOS_VERSION = "agreedToSVersion";
    public static final String PROPERTYNAME_JSON_DATA = "jsonData";

    /**
     * PFS-5732: Context suffix that marks an email address as delivered by SAML/Shibboleth. Analogous to the LDAP
     * search base that is appended to email addresses imported from LDAP.
     */
    public static final String EMAIL_CONTEXT_SAML = "saml";

    /**
     * INT-1829: JSON data key, true while the account still has to replace a password that was stored as a legacy
     * MD5 / SHA-256 hash at login. Any newly set password clears it.
     */
    public static final String JSON_KEY_PASSWORD_CHANGE_REQUIRED = "passwordChangeRequired";

    @Id
    private String oid;
    @Column(nullable = false, unique = true)
    private String username;
    private String password;
    // PFS-862: One time token password
    @Column(length = 127)
    private String otp;

    // PFC-2455: Tokens for federation services
    @ElementCollection(targetClass = String.class)
    @CollectionTable(name = "Account_tokens", joinColumns = @JoinColumn(name = "oid"))
    @MapKeyJoinColumn(name = "serviceInfo_id")
    @Column(name = "tokenSecret")
    @BatchSize(size = 1337)
    @Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
    @LazyCollection(LazyCollectionOption.FALSE)
    private Map<ServerInfo, String> tokens;

    @Column(length = 15)
    private String language;

    @Column(length = 511)
    private String ldapDN;

    @Column(length = 2047)
    private String shibbolethPersistentID;
    private Date registerDate;
    private Date lastLoginDate;
    @ManyToOne
    @JoinColumn(name = "lastLoginFrom_id")
    private MemberInfo lastLoginFrom;
    private boolean proUser;
    /**
     * PFS-3171: Maximum number of allowed folders. Values can be: <code>null</code> for unlimited folders,
     * 0 for no allowed folders at all. or a value >0 for a limit
     */
    private Integer maxFolders;

    @Column(length = 63)
    private String title;
    @Column(length = 127)
    private String firstname;
    @Column(length = 127)
    private String surname;
    @Column(length = 63)
    private String telephone;

    @Column(length = 511)
    private String twoFactorAuthenticationToken;

    @Column(length = 255)
    private String encodedRecoveryPhrase;

    // PFS-1656
    @Column(length = 2047)
    private String jsonData;

    @Column(length = 2047)
    private String notes;

    // PFS-1446
    @Column(length = 511)
    private String basePath;

    @Column(nullable = true, unique = false)
    private String organizationOID;

    // PF-526
    private Date activated;

    /**
     * The list of computers associated with this account.
     */
    @ManyToMany
    @JoinTable(name = "Account_Computers", joinColumns = @JoinColumn(name = "oid"), inverseJoinColumns = @JoinColumn(name = "id"))
    @BatchSize(size = 1337)
    @Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
    @LazyCollection(LazyCollectionOption.FALSE)
    private Collection<MemberInfo> computers;

    /**
     * Server where the folders of this account are hosted on.
     */
    @ManyToOne
    @JoinColumn(name = "serverInfo_id")
    private ServerInfo server;

    /**
     * PFS-992: If this account is static and won't be switch automatically by
     * ClusterManager.
     */
    private boolean serverStatic;

    @Deprecated
    @Transient
    private Collection<String> licenseKeyFiles;

    /**
     * The possible license key files of this account.
     * <code>AccountService.getValidLicenseKey</code>.
     */
    @ElementCollection
    @CollectionTable(name = "Account_licenseKeyFileList", joinColumns = @JoinColumn(name = "Account_oid"))
    @OrderColumn(name = "IDX_LICENSE")
    @Column(name = "element")
    @Cascade(value = {CascadeType.ALL})
    @BatchSize(size = 1337)
    @Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
    @LazyCollection(LazyCollectionOption.FALSE)
    private List<String> licenseKeyFileList;

    /**
     * The maximum number of devices to automatically re-license if required
     */
    private int autoRenewDevices;

    /**
     * Don't auto re-license after that date.
     */
    private Date autoRenewTill;

    /**
     * The default-synced folder of the user. May be null.
     * <p>
     * TRAC #991.
     */
    @ManyToOne
    @JoinColumn(name = "defaultSyncFolder_id")
    private FolderInfo defaultSynchronizedFolder;

    @ElementCollection
    @CollectionTable(name = "Account_permissions", joinColumns = @JoinColumn(name = "Account_oid"))
    @Type(type = "permissionType")
    @Column(name = "element")
    @BatchSize(size = 1337)
    /* Cached (PFS-5878) since a change to it reaches the other nodes (PFS-5913). The region's TTL is short
     * on purpose: a copy left behind by a lost broadcast grants a permission twice and fails the login. */
    @Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
    @LazyCollection(LazyCollectionOption.FALSE)
    private Collection<Permission> permissions;

    @ManyToMany
    @JoinTable(name = "Account_Groups", joinColumns = @JoinColumn(name = "Account_oid"), inverseJoinColumns = @JoinColumn(name = "AGroup_oid"))
    /* The collection is eager, so loading many accounts loads as many group collections - one round
     * trip each without this. permissions and computers next door have carried it all along; this one
     * was missed. A run over all accounts (the periodic check walks 17 392 of them) pays for it in
     * full. */
    @BatchSize(size = 1337)
    @Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
    @LazyCollection(LazyCollectionOption.FALSE)
    private Collection<Group> groups;

    /**
     * The possible email address of this account.
     */
    @ElementCollection
    @CollectionTable(name = "Account_emails", joinColumns = @JoinColumn(name = "Account_oid"))
    @OrderColumn(name = "IDX_EMAIL")
    @Cascade(value = {CascadeType.ALL})
    @BatchSize(size = 1337)
    @Column(name = "element", length = 512)
    @Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
    @LazyCollection(LazyCollectionOption.FALSE)
    private List<String> emails;

    @Embedded
    @Fetch(FetchMode.JOIN)
    private CustomFields customFields;

    @Embedded
    @Fetch(FetchMode.JOIN)
    private OnlineStorageSubscription osSubscription;

    private int agreedToSVersion;

    @Embedded
    @Fetch(FetchMode.JOIN)
    public AuditFields auditFields = new AuditFields();

    /**
     * PFS-6202: The permissions, groups and login secrets as this copy read or stored them last - what it changed
     * itself is the difference to them. {@code null} for an account that did not come from the database, e.g. a new one.
     */
    private transient List<Permission> loadedPermissions;
    private transient List<Group> loadedGroups;
    /**
     * The folders whose permission was set or revoked on this copy since, and how often: also set to what it was is the
     * last word, whatever another copy stored meanwhile.
     */
    private transient Map<String, Integer> changedFolders;
    private transient String loadedPassword;
    private transient String loadedOTP;
    /** The thread that stores this copy, until it knows the outcome. */
    private transient Thread storing;
    /** This copy was deleted: it is never stored again. */
    private transient boolean deleted;
    private static final long MAX_WAIT_FOR_OTHER_STORE_MS = 10_000;

    Account() {
        // Generate unique id
        this(IdGenerator.makeId());
    }

    Account(String oid) {
        Reject.ifBlank(oid, "OID");
        this.oid = oid;
        this.permissions = new CopyOnWriteArrayList<Permission>();
        this.osSubscription = new OnlineStorageSubscription();
        this.customFields = new CustomFields();
        this.licenseKeyFiles = new CopyOnWriteArrayList<>();
        this.computers = new CopyOnWriteArrayList<>();
        this.licenseKeyFileList = new CopyOnWriteArrayList<>();
        this.groups = new CopyOnWriteArrayList<>();
        this.emails = new CopyOnWriteArrayList<>();
        this.tokens = new ConcurrentHashMap<>();
        // SP-7193: Every new account carries its creation date, whichever path creates it. Accounts loaded from
        // the database are populated field by field afterwards, so an old record without a date stays as it is.
        this.registerDate = new Date();
    }

    /**
     * Init from D2D message
     *
     * @param mesg Message to use data from
     **/
    public Account(AbstractMessage mesg) {
        initFromD2D(mesg);
    }

    /**
     * @return a leightweight/reference object to this account.
     */
    public AccountInfo createInfo() {
        return new AccountInfo(oid, username, getDisplayName());
    }

    // Basic permission stuff *************************************************

    public synchronized void grant(Permission... newPermissions) {
        Reject.ifNull(newPermissions, "Permission is null");

        for (Permission p : newPermissions) {
            if (isInvalidGrant(p)) {
                continue;
            }
            if (isAlreadyGranted(p)) {
                continue;
            }
            if (p instanceof FolderPermission) {
                revokeAllFolderPermission(((FolderPermission) p).getFolder());
            }
            permissions.add(p);
            markChanged(p);
        }

        LOG.fine("Granted permission to " + this + ": " + Arrays.asList(newPermissions));
    }

    public synchronized void revoke(Permission... revokePermissions) {
        Reject.ifNull(revokePermissions, "Permission is null");
        for (Permission p : revokePermissions) {
            Reject.ifNull(p, "Permission is null");
            markChanged(p);
            if (permissions.remove(p)) {
                LOG.fine("Revoked permission from " + this + ": " + p);
            }
        }
    }

    /**
     * Revokes any permission to a folders.
     *
     * @param foInfo the folder.
     */
    public void revokeAllFolderPermission(FolderInfo foInfo) {
        revoke(FolderPermission.read(foInfo),
                FolderPermission.readWrite(foInfo), FolderPermission.admin(foInfo),
                FolderPermission.owner(foInfo));
    }

    /**
     * Revokes permission on ALL folders
     */
    public void revokeAllFolderPermission() {
        // Revokes permission on ALL folders
        for (Permission p : permissions) {
            if (p instanceof FolderPermission) {
                revoke(p);
            }
        }
    }

    public synchronized void revokeAllPermissions() {
        if (LOG.isLoggable(Level.FINE)) {
            LOG.fine("Revoking all permission from " + this + ": "
                    + permissions);
        }
        permissions.clear();
    }

    public boolean hasPermission(Permission permission) {
        return hasPermission(permission, null);
    }

    /**
     * PFS-5966: {@link #hasPermission(Permission)} with the interrupted subfolders of the folder's tree given - for a
     * tree not mounted here, whose ones the index does not know.
     *
     * @param barriers the interrupted subfolders of the tree, {@code null} for the ones the index knows
     */
    public boolean hasPermission(Permission permission, FolderInfo[] barriers) {
        Reject.ifNull(permission, "Permission is null");
        if (permissions == null) {
            LOG.severe("Illegal account " + username + ", permissions is null");
            return false;
        }
        for (Permission p : permissions) {
            if (p == null) {
                LOG.severe("Got null permission on " + this);
                continue;
            }
            if (p.equals(permission)) {
                return true;
            }
            if (FolderPermission.grants(p, permission, barriers)) {
                return true;
            }
        }
        for (Group g : groups) {
            if (g.hasPermission(permission, barriers)) {
                return true;
            }
        }
        return false;
    }

    private boolean isInvalidGrant(Permission p) {
        Reject.ifNull(p, "Permission is null");
        if (p instanceof FolderPermission) {
            FolderInfo foInfo = ((FolderPermission) p).getFolder();
            if (foInfo.isMetaFolder()) {
                LOG.warning(this + ": Not allowed to grant permissions on meta " + foInfo);
                return true;
            }
            if (p instanceof FolderOwnerPermission) {
                // PFC-3543: an interrupted subfolder (inheritance broken) is treated as an
                // independent folder and gets its own owner (= the top folder's owner) for
                // ownership/quota. Only a still-inheriting subfolder may not have an owner.
                Reject.ifTrue(foInfo.isSubFolder() && foInfo.inheritsPermissions(),
                    foInfo + ": Cannot grant owner permission on inheriting subfolder");
            }
        }
        return false;
    }

    private boolean isAlreadyGranted(Permission permission) {
        if (permission instanceof FolderPermission) {
            FolderInfo folder = ((FolderPermission) permission).getFolder();
            for (Permission p : permissions) {
                if (p instanceof FolderPermission) {
                    FolderPermission fp = (FolderPermission) p;
                    if (fp.getFolder().equals(folder) && fp.implies(permission)) {
                        return true;
                    }
                }
            }
            return false;
        }
        for (Permission p : permissions) {
            if (p.equals(permission)) {
                return true;
            }
        }
        return false;
    }

    public boolean hasAnyFolderAdmin() {
        for (Permission p : permissions) {
            if (p == null) {
                continue;
            }
            if (p instanceof FolderPermission) {
                AccessMode mode = ((FolderPermission) p).getMode();
                if (mode.equals(AccessMode.ADMIN)
                        || mode.equals(AccessMode.OWNER)) {
                    return true;
                }
            }
        }

        for (Group g : groups) {
            if (g != null && g.hasAnyFolderAdmin()) {
                return true;
            }
        }

        return false;
    }

    public Collection<Permission> getPermissions() {
        return Collections.unmodifiableCollection(permissions);
    }

    /**
     * The EFFECTIVE {@link FolderPermission} of this {@link Account} on a folder: its own permissions,
     * the ones from its (nested) groups, and the ones inherited from the top folder all count. On a
     * subfolder the result can therefore be higher than what is granted on that subfolder itself - use
     * {@link #getDirectPermissionFor(FolderInfo)} when the question is what was granted HERE.
     *
     * @param foInfo the folder to get the permission on
     * @return a FolderPermission with the effective {@code AccessMode}, {@code null} for no access
     */
    public FolderPermission getPermissionFor(FolderInfo foInfo) {
        return FolderPermission.get(foInfo, getAllowedAccess(foInfo));
    }

    /**
     * PFS-5510: The {@link FolderPermission} granted DIRECTLY on the given folder - own permissions
     * only, matched on exactly that folder. Groups do not count, and nothing is inherited from the top
     * folder, so an ACL view can tell an explicit grant apart from an inherited one. The counterpart is
     * {@link #getPermissionFor(FolderInfo)}, which answers the effective access.
     *
     * @param foInfo the folder to get the direct permission on
     * @return the granted FolderPermission, or {@code null} if none is granted on that folder itself
     */
    public FolderPermission getDirectPermissionFor(FolderInfo foInfo) {
        Reject.ifNull(foInfo, "Folder info is null");
        for (Permission p : permissions) {
            if (p instanceof FolderPermission) {
                FolderPermission fp = (FolderPermission) p;
                if (foInfo.equals(fp.getFolder())) {
                    return fp;
                }
            }
        }
        return null;
    }

    /**
     * @return An unmodifiable collection of all
     * {@link OrganizationAdminPermission OrganizationAdminPermissions}.
     * If the user does not have any OrganizationAdminPermission, an
     * empty collection will be returned.
     */
    public Collection<OrganizationAdminPermission> getOrgAdminPermissions() {
        Collection<OrganizationAdminPermission> orgAdmins = new ArrayList<>();
        for (Permission perm : permissions) {
            if (perm instanceof OrganizationAdminPermission) {
                orgAdmins.add((OrganizationAdminPermission) perm);
            }
        }
        return Collections.unmodifiableCollection(orgAdmins);
    }

    /**
     * @param folder
     * @return the permission on the given folder. AccessMode.NO_ACCESS for no
     * access.
     */
    public AccessMode getAllowedAccess(FolderInfo folder) {
        return getAllowedAccess(folder, (FolderInfo[]) null);
    }

    /**
     * PFS-5966: {@link #getAllowedAccess(FolderInfo)} with the interrupted subfolders of the folder's tree given.
     *
     * @param barriers the interrupted subfolders of the tree, {@code null} for the ones the index knows
     */
    public AccessMode getAllowedAccess(FolderInfo folder, FolderInfo[] barriers) {
        if (hasPermission(FolderPermission.owner(folder), barriers)) {
            return FolderPermission.owner(folder).getMode();
        } else if (hasPermission(FolderPermission.admin(folder), barriers)) {
            return FolderPermission.admin(folder).getMode();
        } else if (hasPermission(FolderPermission.readWrite(folder), barriers)) {
            return FolderPermission.readWrite(folder).getMode();
        } else if (hasPermission(FolderPermission.read(folder), barriers)) {
            return FolderPermission.read(folder).getMode();
        }
        return AccessMode.NO_ACCESS;
    }

    /**
     * PFS-5510: The EFFECTIVE access on the addressed location: resolves the innermost subfolder the
     * account holds a permission on - directly or through (nested) groups - that encloses
     * ({@code folder} + {@code relativeName}) and evaluates the access there. Purely structure-based
     * (permission lists carry the subfolder FolderInfos incl. their location), so it works without a
     * mounted folder. For an INHERITING subfolder the result is never lower than the plain
     * {@link #getAllowedAccess(FolderInfo)}, since top-folder permissions inherit downward. Accepts a
     * top folder or a subfolder as {@code folder}.
     * <p>
     * Interrupted permission inheritance (PFC-3543) is honored by the resolution itself: an interrupted
     * subfolder is a barrier it does not look past, also when the account holds no permission on it and
     * therefore does not carry it in its own permission structures. Evaluating at the barrier then
     * yields {@link AccessMode#NO_ACCESS}, since a top permission does not imply a decoupled subfolder,
     * while a permission granted directly on it (or on a subfolder below it) still counts.
     *
     * @param folder       the addressed folder (top folder or shared subfolder)
     * @param relativeName the addressed path relative to {@code folder}, may be blank
     * @return the effective access mode, {@link AccessMode#NO_ACCESS} for none
     */
    public AccessMode getAllowedAccess(FolderInfo folder, String relativeName) {
        FolderInfo governing = FolderInfo.findEnclosingSubFolder(getFolders(), folder, relativeName);
        return getAllowedAccess(governing != null ? governing : folder);
    }

    /**
     * @return {@code True} if user is member of an {@link Organization} and has
     * {@link OrganizationAdminPermission} for this organization, {@code false} otherwise.
     */
    public boolean isAdminOfOwnOrganization() {
        if (isBlank(organizationOID)) {
            return false;
        }
        return hasPermission(new OrganizationAdminPermission(organizationOID));
    }

    /**
     * @return {@code True} if user has any {@link OrganizationAdminPermission}
     * or {@link OrganizationCreatePermission}, {@code false} otherwise.
     */
    public boolean isAdminOfAnyOrganization() {
        if (hasPermission(OrganizationCreatePermission.INSTANCE)) {
            return true;
        }

        for (Permission p : permissions) {
            if (p instanceof OrganizationAdminPermission) {
                return true;
            }
        }

        return false;
    }

    public boolean isInSameOrganization(Account other) {
        return Util.equals(organizationOID, other.getOrganizationOID());
    }

    /**
     * Checks whether this account owns a folder with the specified name.
     * <p>
     * The comparison is case-insensitive and is performed against both the folder's
     * internal name and its localized (display) name. All folders returned by
     * {@link #getFoldersCharged()} are examined.
     * </p>
     *
     * @param folderName
     *        the name of the folder to look for; if {@code null}, the method will
     *        always return {@code false}
     *
     * @return {@code true} if a folder exists whose name or localized name matches
     *         the given {@code folderName} (case-insensitive), otherwise {@code false}
     */
    public boolean ownsFolderWithName(String folderName) {
        if (folderName == null) {
            return false;
        }
        for (FolderInfo folderInfo : getFoldersCharged()) {
            if (folderName.equalsIgnoreCase(folderInfo.getName())
                    || folderName.equalsIgnoreCase(folderInfo.getLocalizedName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The folders this account gets charged for - the ones it OWNS. Only its own permissions are
     * examined: a group never owns a folder (see {@code Group.isInvalidGrant}), ownership carries the
     * quota and the charging and therefore belongs to an account. Every ownership path on the server
     * grants to an Account only.
     * <p>
     * PFC-3543: An interrupted subfolder counts as a folder of its own here, since it is decoupled and
     * gets its own owner. A still-inheriting subfolder can never have one.
     *
     * @return the folders this account gets charged for, each one once
     */
    public Collection<FolderInfo> getFoldersCharged() {
        if (permissions.isEmpty()) {
            return Collections.emptyList();
        }
        Collection<FolderInfo> folders = new LinkedHashSet<>();
        for (Permission p : permissions) {
            if (p instanceof FolderOwnerPermission) {
                FolderPermission fp = (FolderPermission) p;
                folders.add(fp.getFolder());
            }
        }
        return folders;
    }

    public FolderInfo getFolderPersonalFiles() {
        for (FolderInfo folderInfo : getFoldersCharged()) {
            if (folderInfo.getName().equals(Constants.FOLDER_PERSONAL_FILES)) {
                return folderInfo;
            }
        }
        return null;
    }

    /**
     * @return all folders the account has directly at folder read permission
     * granted.
     */
    public Collection<FolderInfo> getFolders() {
        /* A set, not a list: the group folders used to be de-duplicated with contains() over the list, one scan
         * per group folder, and this method is walked by every permission evaluation - an account in groups
         * holding a few hundred folders paid that quadratically. Insertion order is kept. The direct permissions
         * cannot collide anyway, grant() keeps at most one permission per folder; and where a folder does show
         * up twice, counting it twice (getMaxFolders, nFolder) was never the intention. */
        Set<FolderInfo> folderInfos = new LinkedHashSet<>(permissions.size());
        for (Permission permission : permissions) {
            if (permission instanceof FolderPermission) {
                FolderPermission fp = (FolderPermission) permission;
                if (fp.getFolder() != null) {
                    folderInfos.add(fp.getFolder());
                }
            }
        }
        for (Group g : groups) {
            if (g == null) {
                continue;
            }
            for (FolderInfo f : g.getAllFolders()) {
                if (f != null) {
                    folderInfos.add(f);
                }
            }
        }
        return folderInfos;
    }

    public void internFolderInfos() {
        for (Permission permission : permissions) {
            if (permission instanceof FolderPermission) {
                FolderPermission fp = (FolderPermission) permission;
                fp.folder = fp.folder.intern();
            }
        }
    }

    public synchronized void addGroup(Group... group) {
        Reject.ifNull(group, "Group is null");
        for (Group g : group) {
            if (!groups.contains(g)) {
                groups.add(g);
            }
        }
    }

    public synchronized void removeGroup(Group... group) {
        Reject.ifNull(group, "Group is null");
        for (Group g : group) {
            groups.remove(g);
        }
    }

    // Accessing / API ********************************************************

    /**
     * @return true if this is a valid account
     */
    public boolean isValid() {
        return username != null;
    }

    public String getOID() {
        return oid;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        String oldUsername = this.username;
        this.username = username;
        adaptBasePathToUsername(oldUsername);
    }

    /**
     * PFS-5684: On a rename, move the account's base path along with the username, but only if the base path's last
     * element still is the old username - a base path set to something else is an admin's explicit choice and stays.
     *
     * @param oldUsername the username before the rename
     */
    private void adaptBasePathToUsername(String oldUsername) {
        if (isBlank(basePath) || isBlank(oldUsername) || isBlank(username) || username.equals(oldUsername)) {
            return;
        }
        // Keep trailing separators as they are, they are not part of the last path element
        int end = basePath.length();
        while (end > 0 && (basePath.charAt(end - 1) == '/' || basePath.charAt(end - 1) == '\\')) {
            end--;
        }
        String trailing = basePath.substring(end);
        String path = basePath.substring(0, end);
        int i = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        String lastElement = path.substring(i + 1);
        // The directory may hold the plain username or the one stripped of invalid filename chars
        if (!lastElement.equalsIgnoreCase(oldUsername)
            && !lastElement.equalsIgnoreCase(PathUtils.removeInvalidFilenameChars(oldUsername)))
        {
            return;
        }
        basePath = path.substring(0, i + 1) + PathUtils.removeInvalidFilenameChars(username) + trailing;
        // FINE, not INFO: the username is personal data (PII).
        LOG.fine("Account renamed. New base path: " + basePath);
    }

    public String getDisplayName() {
        if (StringUtils.isNotBlank(firstname)
                || StringUtils.isNotBlank(surname)) {
            String t = isBlank(title) ? "" : title.trim() + " ";
            String fn = (firstname == null ? "" : firstname).trim();
            String sn = (surname == null ? "" : surname).trim();

            if (isBlank(fn)) {
                return t + sn;
            }
            if (isBlank(sn)) {
                return t + fn;
            }

            return (t + fn + " " + sn).trim();
        } else if (StringUtils.isNotBlank(username) && authByShibboleth()
                && !emails.isEmpty()) {
            return this.getEmails().get(0);
        } else if (!emails.isEmpty() && StringUtils.isNotBlank(emails.get(0))) {
            return this.getEmails().get(0);
        }

        return username;
    }

    public String getPassword() {
        return password;
    }

    public void setPasswordPlain(String prefix, String password) {
        this.password = prefix + password;
    }

    @Deprecated
    public void setPasswordSalted(String password) {
        this.password = LoginUtil.hashAndSalt(password);
        setPasswordChangeRequired(false);
    }

    public void setPasswordSalted(char[] password) {
        this.password = LoginUtil.hashAndSalt(password);
        setPasswordChangeRequired(false);
    }

    /**
     * INT-1829: @return true if the account logged in with a legacy password hash and has to choose a new password.
     */
    public boolean isPasswordChangeRequired() {
        return jsonData != null && jsonData.contains(JSON_KEY_PASSWORD_CHANGE_REQUIRED)
            && getJSONObject().optBoolean(JSON_KEY_PASSWORD_CHANGE_REQUIRED, false);
    }

    /**
     * INT-1829: Marks that the current password has to be replaced. Cleared by every new password.
     */
    public void setPasswordChangeRequired(boolean required) {
        if (required == isPasswordChangeRequired()) {
            return;
        }
        JSONObject o = getJSONObject();
        try {
            if (required) {
                o.put(JSON_KEY_PASSWORD_CHANGE_REQUIRED, true);
            } else {
                o.remove(JSON_KEY_PASSWORD_CHANGE_REQUIRED);
            }
        } catch (JSONException e) {
            LOG.severe(username + ": Unable to set " + JSON_KEY_PASSWORD_CHANGE_REQUIRED + "=" + required + ". " + e);
            return;
        }
        setJSONObject(o);
    }

    /**
     * @param pwCandidate
     * @return true if the password candidate matches the password of the
     * account.
     */
    public boolean passwordMatches(char[] pwCandidate) {
        return LoginUtil.matches(pwCandidate, password);
    }

    //  PFS-862: OTP Handling

    public String getOTP() {
        return otp;
    }

    public String generateAndSetOTP() {
        this.otp = LoginUtil.generateOTP();
        return this.otp;
    }

    public void invalidateOTP() {
        this.otp = null;
    }

    // PFS-2455: Start

    /**
     * Sets a new token to authenticate at the federation service/server
     *
     * @param fedServiceInfo the federation service
     * @param tokenSecret    the token secret, which can be used for authentication.
     * @return if the token is new.
     */
    public void setToken(ServerInfo fedServiceInfo, String tokenSecret) {
        Reject.ifNull(fedServiceInfo, "fedServiceInfo");
        Reject.ifFalse(fedServiceInfo.isFederatedService(),
                "Setting token only possible for federation services");
        if (LOG.isLoggable(Level.FINE)) {
            LOG.fine(username + ": setToken for " + fedServiceInfo + " to " + tokenSecret);
        }
        tokens.put(fedServiceInfo, tokenSecret);
    }

    /**
     * Removes the token for the federation service.
     *
     * @param fedServiceInfo the federation service
     */
    public void removeToken(ServerInfo fedServiceInfo) {
        Reject.ifNull(fedServiceInfo, "fedServiceInfo");
        Reject.ifFalse(fedServiceInfo.isFederatedService(),
                "Setting token only possible for federation services");
        tokens.remove(fedServiceInfo);
    }

    /**
     * @param fedServiceInfo the federation service
     * @return the token secret for authentication or null.
     */
    public String getToken(ServerInfo fedServiceInfo) {
        return tokens.get(fedServiceInfo);
    }

    public Map<ServerInfo, String> getTokens() {
        return Collections.unmodifiableMap(tokens);
    }

    // PFS-2455: End

    /**
     * getLanguage Get account language
     *
     * @return Selected language
     */

    public String getLanguage() {
        return this.language;
    }

    /**
     * setLanguage Set account language
     *
     * @param lang New language
     */

    public void setLanguage(String lang) {
        this.language = lang;
    }

    public String getLdapDN() {
        return ldapDN;
    }

    public void setLdapDN(String ldapDN) {
        this.ldapDN = ldapDN;
    }

    public String getShibbolethPersistentID() {
        return shibbolethPersistentID;
    }

    public void setShibbolethPersistentID(String shibbolethPersistentID) {
        this.shibbolethPersistentID = shibbolethPersistentID;
    }

    public Date getRegisterDate() {
        return registerDate;
    }

    public void setRegisterDate(Date registerDate) {
        this.registerDate = registerDate;
    }

    public OnlineStorageSubscription getOSSubscription() {
        return osSubscription;
    }

    public void setOSSubscription(OnlineStorageSubscription osSubscription) {
        this.osSubscription = osSubscription;
    }

    public boolean hasOwnStorage() {
        return osSubscription.getStorageSize() != 0;
    }

    public String getBasePath() {
        return basePath;
    }

    public void setBasePath(String basePath) {
        this.basePath = basePath;
    }

    public String getOrganizationOID() {
        return organizationOID;
    }

    public void setOrganizationOID(String organizationOID) {
        this.organizationOID = organizationOID;
    }

    public boolean isMemberOfOrganization() {
        return isNotBlank(organizationOID);
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getFirstname() {
        return firstname;
    }

    public void setFirstname(String firstname) {
        this.firstname = firstname;
    }

    public String getSurname() {
        return surname;
    }

    public void setSurname(String surname) {
        this.surname = surname;
    }

    public String getTelephone() {
        return telephone;
    }

    public void setTelephone(String telephone) {
        this.telephone = telephone;
    }

    public CustomFields getCustomFields() {
        if (customFields == null) {
            customFields = new CustomFields();
        }
        return customFields;
    }

    public String getCustom1() {
        return getCustomFields().getCustom1();
    }

    public void setCustom1(String custom1) {
        getCustomFields().setCustom1(custom1);
    }

    public String getCustom2() {
        return  getCustomFields().getCustom2();
    }

    public void setCustom2(String custom2) {
        getCustomFields().setCustom2(custom2);
    }

    public String getCustom3() {
        return  getCustomFields().getCustom3();
    }

    public void setCustom3(String custom3) {
        getCustomFields().setCustom3(custom3);
    }

    /**
     * Returns the raw JSON payload as a String.
     * <p>
     * ⚠️ This method should only be used when access to the unparsed,
     * raw JSON string is explicitly required (e.g. for logging,
     * debugging, or passing through unchanged).
     * Prefer {@link #getJSONObject()} for structured access.
     *
     * @return the raw JSON data string
     */
    public String getJSONData() {
        return jsonData;
    }

    /**
     * Returns the JSON payload parsed into a {@link JSONObject}.
     * <p>
     * This method should be used for all structured access to the
     * JSON content. It *always* returns a valid {@code JSONObject}.
     * Even if the underlying raw string is null, empty, or invalid,
     * a non-null (possibly empty) {@code JSONObject} is returned.
     *
     * @return a non-null JSONObject representing the JSON payload
     */
    public JSONObject getJSONObject() {
        if (isBlank(jsonData)) {
            return new JSONObject();
        }
        try {
            return new JSONObject(jsonData);
        } catch (JSONException e) {
            LOG.warning("Resetting JSON data for " + username + ". Illegal value '" + jsonData
                    + "'. " + e.getMessage());
            return new JSONObject();
        }
    }

    public void setJSONObject(JSONObject jsonObject) {
        if (jsonObject == null || jsonObject.length() == 0) {
            this.jsonData = null;
            return;
        }
        this.jsonData = jsonObject.toString();
    }

    public void setJSONData(String jsonData) {
        this.jsonData = jsonData;
    }

    public void put(String key, String value) {
        JSONObject o = getJSONObject();
        try {
            o.put(key, value);
        } catch (JSONException e) {
            LOG.severe("Unable to set extra information in JSON format to "
                    + username + ": " + key + "=" + value + ". " + e);
            return;
        }
        setJSONObject(o);
    }

    public void put(String key, long value) {
        JSONObject o = getJSONObject();
        try {
            o.put(key, value);
        } catch (JSONException e) {
            LOG.severe("Unable to set extra information in JSON format to "
                    + username + ": " + key + "=" + value + ". " + e);
            return;
        }
        setJSONObject(o);
    }

    public boolean authByShibboleth() {
        return StringUtils.isNotBlank(shibbolethPersistentID);
    }

    public boolean authByLDAP() {
        return StringUtils.isNotBlank(ldapDN);
    }

    public boolean authByRADIUS() {
        // Fine a better way:
        return notes != null && notes.toLowerCase().contains("radius");
    }

    public boolean authByDatabase() {
        return !authByLDAP() && !authByRADIUS() && !authByShibboleth();
    }

    /**
     * Get auth type of {@link Account}
     *
     * @return Name of the auth type
     **/

    public String getAuthType() {
        if (authByShibboleth()) {
            return "shibboleth";
        } else if (authByLDAP()) {
            return "ldap";
        } else if (authByRADIUS()) {
            return "radius";
        } else if (authByDatabase()) {
            return "database";
        } else {
            return "unknown";
        }
    }

    // PFS-742: TODO Add EXTRA Field for this later
    public boolean isSendEmail() {
        if (isBlank(getCustom2())) {
            return true;
        }
        return !getCustom2().toUpperCase().contains("NOEMAIL");
    }

    public void setSendEmail(boolean sendEmail) {
        if (!sendEmail) {
            setCustom2("NOEMAIL");
        } else {
            setCustom2(null);
        }
    }

    public String getNotes() {
        return notes;
    }

    public void setNotes(String notes) {
        this.notes = StringUtils.cutNotes(notes);
    }

    /**
     * Adds a line of info with the current date to the notes of that account.
     *
     * @param infoText
     */
    public void addNotesWithDate(String infoText) {
        if (isBlank(infoText)) {
            return;
        }
        String infoLine = Format.formatDateCanonical(new Date());
        infoLine += ": ";
        infoLine += infoText;
        String newNotes;
        if (isBlank(notes)) {
            newNotes = infoLine;
        } else {
            newNotes = notes + "\n" + infoLine;
        }
        setNotes(newNotes);
    }

    public ServerInfo getServer() {
        return server;
    }

    public void setServer(ServerInfo server) {
        this.server = server;
    }

    public boolean isServerStatic() {
        return serverStatic;
    }

    public void setServerStatic(boolean serverStatic) {
        this.serverStatic = serverStatic;
    }

    public FolderInfo getDefaultSynchronizedFolder() {
        return defaultSynchronizedFolder;
    }

    public void setDefaultSynchronizedFolder(
            FolderInfo defaultSynchronizedFolder) {
        this.defaultSynchronizedFolder = defaultSynchronizedFolder;
    }

    public MemberInfo getLastLoginFrom() {
        return lastLoginFrom;
    }

    /**
     * @param lastLoginFrom
     * @return true if this is a new computer. false if not.
     */
    public boolean setLastLoginFrom(MemberInfo lastLoginFrom) {
        this.lastLoginFrom = lastLoginFrom;

        // Set login date
        touchLogin();

        // Ensure initialization
        getDevices();
        if (lastLoginFrom != null && !computers.contains(lastLoginFrom)) {
            computers.add(lastLoginFrom);
            return true;
        }
        return false;
    }

    public Date getLastLoginDate() {
        return lastLoginDate;
    }

    /**
     * Sets the last login date to NOW.
     */
    public void touchLogin() {
        lastLoginDate = new Date();
    }

    /**
     * @return the devices this account is associated with.
     */
    public Collection<MemberInfo> getDevices() {
        return Collections.unmodifiableCollection(computers);
    }

    /**
     * Adds a device/computer to the list of associated devices.
     *
     * @param nodeInfo
     */
    public void addDevice(MemberInfo nodeInfo) {
        Reject.ifNull(nodeInfo, "NodeInfo");
        synchronized (computers) {
            if (!computers.contains(nodeInfo)) {
                computers.add(nodeInfo);
            }
        }
    }

    /**
     * Removes a device/computer from the list of associated devices.
     *
     * @param nodeInfo
     * @return true if the device was removed, false if the device was not in
     * list
     */
    public boolean removeDevice(MemberInfo nodeInfo) {
        Reject.ifNull(nodeInfo, "NodeInfo");
        return computers.remove(nodeInfo);
    }

    public Collection<Group> getGroups() {
        return Collections.unmodifiableCollection(groups);
    }

    /**
     * @return all groups that were synchronized via LDAP/AD
     */
    public Collection<Group> getLdapGroups() {
        Collection<Group> ldapGroups = new ArrayList<>();

        for (Group g : groups) {
            if (StringUtils.isNotBlank(g.getLdapDN())) {
                ldapGroups.add(g);
            }
        }

        return ldapGroups;
    }

    public void addLicenseKeyFile(String filename) {
        if (licenseKeyFileList.contains(filename)) {
            return;
        }
        licenseKeyFileList.add(filename);
    }

    public List<String> getLicenseKeyFiles() {
        return licenseKeyFileList;
    }

    public boolean addEmail(String email) {
        Reject.ifBlank(email, "Email");
        email = email.trim().toLowerCase();
        if (emails.contains(email)) {
            return false;
        }
        emails.add(email);
        return true;
    }

    public boolean addEmailAsFirst(String email) {
        Reject.ifBlank(email, "Email");
        email = email.trim().toLowerCase();
        if (emails.contains(email)) {
            return false;
        }
        emails.add(0, email);
        return true;
    }


    /**
     * Adds an email address to the account, combined with its corresponding LDAP identifier
     *
     * @param email The email address
     * @param ldapSearchBase  The LDAP search context of the email address
     * @return true if the email address was added
     */
    public boolean addEmail(String email, String ldapSearchBase) {
        Reject.ifBlank(email, "Email");
        Reject.ifBlank(ldapSearchBase, "LDAP");
        email = email.trim().toLowerCase();
        ldapSearchBase = ldapSearchBase.trim().toLowerCase();
        // If email address with LDAP search context is already in email list, return
        if (emails.contains(email + ":" + ldapSearchBase)) {
            boolean store = false;
            // Remove possible duplicates without LDAP search context
            while (emails.contains(email)) {
                emails.remove(email);
                store = true;
            }
            return store;
        }
        // If email address without LDAP search context is already in emails list, replace the email address
        // (This way the same email address with ANOTHER LDAP context stays unaffected)
        if (emails.contains(email)) {
            int index = emails.indexOf(email);
            emails.remove(index);
            emails.add(index, email + ":" + ldapSearchBase);
            return true;
        }
        // Add email address
        emails.add(email + ":" + ldapSearchBase);
        return true;
    }

    public boolean removeEmail(String email) {
        Reject.ifBlank(email, "Email");
        email = email.toLowerCase().trim();
        // Do only a partial match of the email address because it may also contain LDAP information separated by ":"
        for (String element : emails) {
            if (element.startsWith(email)) {
                return emails.remove(element);
            }
        }
        return emails.remove(email);
    }

    /**
     * Remove the email addresses stored for the account, that are not in the
     * list {@code ldapEmails} but contain the {@code ldapSearchBase} as suffix.
     *
     * @param ldapEmails
     * @param ldapSearchBase
     * @return
     */
    public boolean removeNonExistingLdapEmails(List<String> ldapEmails,
                                               String ldapSearchBase) {
        ldapSearchBase = ldapSearchBase.trim().toLowerCase();
        // Append LDAP context to emails
        for (final ListIterator<String> i = ldapEmails.listIterator(); i
                .hasNext(); ) {
            final String email = i.next().trim().toLowerCase();
            i.set(email + ":" + ldapSearchBase);
        }
        boolean store = false;
        for (String email : emails) {
            // Only check email addresses belonging to the LDAP context
            if ((email.indexOf(":") > 0) && (email.split(":")[1].equalsIgnoreCase(ldapSearchBase))) {
                // If email is no longer existing in LDAP, remove it
                if (!ldapEmails.contains(email)) {
                    emails.remove(email);
                    store = true;
                }
            }
        }
        return store;
    }

    /**
     * PFS-5732: Adds an email address to the account, marked as an email address delivered by SAML/Shibboleth.
     * <p>
     * Analogous to {@link #addEmail(String, String)} for LDAP. In contrast to LDAP an already stored email address
     * of ANOTHER source (plain or LDAP) is replaced by the SAML email address, because SAML is the leading source
     * for accounts that log in via SAML.
     *
     * @param email The email address
     * @return true if the email address was added or replaced an existing one
     */
    public boolean addSamlEmail(String email) {
        Reject.ifBlank(email, "Email");
        email = email.trim().toLowerCase();
        String samlEmail = email + ":" + EMAIL_CONTEXT_SAML;
        // If email address with SAML context is already in email list, only remove the duplicates of other sources
        if (emails.contains(samlEmail)) {
            boolean store = false;
            for (String rawEmail : emails) {
                if (!samlEmail.equals(rawEmail) && email.equals(getEmailAddress(rawEmail))) {
                    emails.remove(rawEmail);
                    store = true;
                }
            }
            return store;
        }
        // If email address is already in emails list without or with LDAP search context, replace the email address
        boolean replaced = false;
        for (String rawEmail : emails) {
            if (!email.equals(getEmailAddress(rawEmail))) {
                continue;
            }
            int index = emails.indexOf(rawEmail);
            emails.remove(index);
            if (!replaced) {
                emails.add(index, samlEmail);
                replaced = true;
            }
        }
        if (replaced) {
            return true;
        }
        // Add email address as first one, so the primary SAML address stays the primary address of the account
        emails.add(0, samlEmail);
        return true;
    }

    /**
     * PFS-5732: Remove the email addresses stored for the account, that are marked as SAML email addresses but are
     * not in the list {@code samlEmails}. Analogous to
     * {@link #removeNonExistingLdapEmails(List, String)} for LDAP.
     *
     * @param samlEmails The email addresses delivered by the identity provider on this login
     * @return true if at least one email address was removed
     */
    public boolean removeNonExistingSamlEmails(Collection<String> samlEmails) {
        Reject.ifNull(samlEmails, "SAML emails");
        // Append SAML context to emails
        List<String> existingEmails = new ArrayList<>(samlEmails.size());
        for (String email : samlEmails) {
            if (isBlank(email)) {
                continue;
            }
            existingEmails.add(email.trim().toLowerCase() + ":" + EMAIL_CONTEXT_SAML);
        }
        boolean store = false;
        for (String email : emails) {
            // Only check email addresses belonging to the SAML context
            if (EMAIL_CONTEXT_SAML.equalsIgnoreCase(getEmailContext(email))) {
                // If email is no longer delivered by the identity provider, remove it
                if (!existingEmails.contains(email)) {
                    emails.remove(email);
                    store = true;
                }
            }
        }
        return store;
    }

    /**
     * PFS-5732w: Remove all email addresses that were imported from LDAP, e.g. because the account is now
     * authenticated and its email addresses are maintained by SAML.
     *
     * @return true if at least one email address was removed
     */
    public boolean removeLdapEmails() {
        boolean store = false;
        for (String email : emails) {
            String context = getEmailContext(email);
            if (context != null && !EMAIL_CONTEXT_SAML.equalsIgnoreCase(context)) {
                emails.remove(email);
                store = true;
            }
        }
        return store;
    }

    /**
     * @param rawEmail an email address, possibly with a context suffix
     * @return the email address without its context suffix
     */
    private static String getEmailAddress(String rawEmail) {
        int index = rawEmail.indexOf(':');
        return index > 0 ? rawEmail.substring(0, index) : rawEmail;
    }

    /**
     * @param rawEmail an email address, possibly with a context suffix
     * @return the context of the email address, e.g. the LDAP search base or {@link #EMAIL_CONTEXT_SAML}, or null
     */
    private static String getEmailContext(String rawEmail) {
        int index = rawEmail.indexOf(':');
        return index > 0 ? rawEmail.substring(index + 1) : null;
    }

    public List<String> getEmails() {
        if (emails == null || emails.isEmpty()) {
            return Collections.emptyList();
        }
        // Create list of emails without LDAP search context information
        List<String> result = new ArrayList<>();
        for (String email : emails) {
            if (email == null) {
                continue;
            }
            int index = email.indexOf(':');
            if (index > 0) {
                result.add(email.substring(0, index));
            } else {
                result.add(email);
            }
        }
        return Collections.unmodifiableList(result);
    }

    public List<String> getRawEmails() {
        return Collections.unmodifiableList(emails);
    }

    /**
     * This method returns an email address to identify or reach this account.
     *
     * @return A mail address related to this account.
     */
    public String getEmail() {
        if (Util.isValidEmail(username)
                && !authByShibboleth()) {
            return username;
        }

        if (!emails.isEmpty()) {
            return getEmails().get(0);
        }

        return null;
    }

    /**
     * Start PFS-1568
     */
    public void clearEmails() {
        emails.clear();
    }

    public int getAutoRenewDevices() {
        return autoRenewDevices;
    }

    public Date getAutoRenewTill() {
        return autoRenewTill;
    }

    public boolean isProUser() {
        return proUser;
    }

    public boolean isLimitedUser() {
        if (!authByDatabase()) {
            return false;
        }
        if (isFederatedAccount()) {
            return false;
        }
        return osSubscription.getStorageSize() <= 0;
    }

    public void setAutoRenew(int autoRenewDevices, Date autoRenewTill,
                             boolean proUser) {
        this.autoRenewDevices = autoRenewDevices;
        this.autoRenewTill = autoRenewTill;
        this.proUser = proUser;
    }

    public boolean willAutoRenew() {
        if (autoRenewDevices <= 0) {
            return false;
        }
        if (autoRenewTill == null) {
            return true;
        }
        return autoRenewTill.after(new Date());
    }

    public Integer getMaxFolders() {
        return maxFolders;
    }

    public void setMaxFolders(int maxFolders) {
        this.maxFolders = Integer.valueOf(maxFolders);
        if (maxFolders < 0) {
            setMaxFoldersUnlimited();
        }
    }

    public boolean isMaxFoldersUnlimited() {
        return maxFolders == null || maxFolders.intValue() < 0;
    }

    public void setMaxFoldersUnlimited() {
        this.maxFolders = null;
    }

    public int getAgreedToSVersion() {
        return agreedToSVersion;
    }

    public void setAgreedToSVersion(int agreedToSVersion) {
        this.agreedToSVersion = agreedToSVersion;
    }

    /**
     * @return the days since the user has registered
     */
    public int getDaysSinceRegistration() {
        if (registerDate == null) {
            return -1;
        }
        long daysSinceRegistration = (System.currentTimeMillis() - registerDate
                .getTime()) / (1000L * 60 * 60 * 24);
        return (int) daysSinceRegistration;
    }

    @Override
    public String toString() {
        return "Account " + username + "/" + oid + ", " + permissions.size()
                + " permissions";
    }

    public String toDetailString() {
        return toString() + ", pro? " + proUser + ", regdate: "
                + Format.formatDateShort(registerDate) + ", licenses: "
                + (licenseKeyFileList != null ? licenseKeyFileList.size() : "n/a")
                + ", " + osSubscription;
    }

    // Convenience/Applogic ***************************************************

    /**
     * Transfer the information of {@code account} into {@code this}.<br />
     * <br />
     * Information that is transferred:
     * <ul>
     * <li>Username as e-mail (if username is a formally valid e-mail address
     * and the account is not authenticated by Shibboleth).</li>
     * <li>All e-mails</li>
     * <li>Quota (if bigger)</li>
     * <li>License files</li>
     * <li>Organization OID (if this is blank)</li>
     * <li>LDAP Distinguished Name (if this is blank)</li>
     * <li>Shibboleth persisten ID (if this is blank)</li>
     * <li>All folder permissions</li>
     * <li>All groups</li>
     * <li>All computers/devices</li>
     * <li>Notes are appended</li>
     * </ul>
     *
     * @param account
     */
    public void mergeAccounts(Account account) {
        Reject.ifNull(account, "Account is null");
        Reject.ifTrue(this.equals(account), "Unable to merge account with itself");

        // Add Username and Emails
        if (Util.isValidEmail(account.getUsername())
                && !account.authByShibboleth()) {
            this.addEmail(account.getUsername());
        }

        for (String email : account.emails) {
            this.addEmail(email);
        }

        // Use the OSSubscription that has provides more space
        if (account.getOSSubscription().getStorageSizeGB() > this.osSubscription.getStorageSizeGB()) {
            this.osSubscription = account.osSubscription;
        }

        // Combine License Key Files
        this.licenseKeyFileList.addAll(account.licenseKeyFileList);

        // Set the Organization OID if this is account is not yet in an Organization
        if (isBlank(this.organizationOID)) {
            this.organizationOID = account.organizationOID;
        }

        if (isBlank(this.ldapDN)) {
            this.ldapDN = account.ldapDN;
        }

        if (isBlank(this.basePath)) {
            this.basePath = account.basePath;
        }

        if (isBlank(this.shibbolethPersistentID)) {
            this.shibbolethPersistentID = account.shibbolethPersistentID;
        }

        // Add permissions
        this.grant(account.permissions.toArray(new Permission[0]));

        // Combine groups
        for (Group newGroup : account.groups) {
            if (!this.groups.contains(newGroup)) {
                this.groups.add(newGroup);
            }
        }

        // Combine computers
        for (MemberInfo computer : account.computers) {
            if (!this.computers.contains(computer)) {
                this.computers.add(computer);
            }
        }

        boolean containsMergeNote = StringUtils.isNotBlank(account.notes)
                && StringUtils.isNotBlank(this.notes)
                && this.notes.contains("Merged with account '"
                + account.getUsername() + "'");

        // Combine Notes
        if (!containsMergeNote) {
            StringBuilder sb = new StringBuilder();
            if (this.notes != null) {
                sb.append(this.notes);
                sb.append("\n");
            }
            if (StringUtils.isNotBlank(account.notes)) {
                sb.append("Begin of notes of ");
                sb.append(account.getUsername());
                sb.append("\n");
                sb.append(account.notes);
                sb.append("\nEND of notes of ");
                sb.append(account.getUsername());
            }
            this.notes = sb.toString();
            this.addNotesWithDate("Merged with account "
                    + account.getUsername());

            int len = sb.length();
            if (len >= 1000) {
                int cut = len - 1000;
                sb.replace(0, cut, "");
                this.notes = sb.toString().trim();
            }
        }

        // last login date
        if (account.lastLoginDate != null) {
            if (this.lastLoginDate == null ||
                    this.lastLoginDate.before(account.lastLoginDate)) {
                this.lastLoginDate = account.lastLoginDate;
            }
        }

        if (account.agreedToSVersion > agreedToSVersion) {
            agreedToSVersion = account.agreedToSVersion;
        }
    }

    /**
     * Enables the selected account:
     * <p>
     * The Online Storage subscription
     * <p>
     * Sets all folders to SyncProfile.BACKUP_TARGET.
     * <p>
     * FIXME: Does only set the folders hosted on the CURRENT server to backup.
     * <p>
     * Account needs to be stored afterwards!!
     *
     * @param controller the controller
     */
    public void enable(Controller controller) {
        Reject.ifNull(controller, "Controller is null");

        getOSSubscription().setWarnedUsageDate(null);
        getOSSubscription().setDisabledUsageDate(null);
        getOSSubscription().setWarnedExpirationDate(null);
        getOSSubscription().setDisabledExpirationDate(null);

        enableSync(controller);
    }

    /**
     * Sets all folders that have SyncProfile.DISABLED to
     * SyncProfile.BACKUP_TARGET_NO_CHANGE_DETECT.
     *
     * @param controller
     * @return the number of folder the sync was re-enabled.
     */
    public int enableSync(Controller controller) {
        Reject.ifNull(controller, "Controller is null");
        int n = 0;
        for (FolderInfo foInfo : getFoldersCharged()) {
            Folder f = foInfo.getFolder(controller);
            if (f == null) {
                continue;
            }
            if (f.getSyncProfile().equals(SyncProfile.DISABLED)) {
                n++;
                SyncProfile p = SyncProfile.getDefault(controller);
                f.setSyncProfile(p);
            }
        }
        return n;
    }

    /**
     * Sets all folders that don't have SyncProfile.DISABLED to
     * SyncProfile.DISABLED.
     *
     * @param controller
     * @return the number of folder the sync was disabled.
     */
    public int disableSync(Controller controller) {
        Reject.ifNull(controller, "Controller is null");
        int nNewDisabled = 0;
        for (FolderInfo foInfo : getFoldersCharged()) {
            Folder folder = foInfo.getFolder(controller);
            if (folder == null) {
                continue;
            }
            if (LOG.isLoggable(Level.FINER)) {
                LOG.finer("Disable download of new files for folder: " + folder
                        + " for " + getUsername());
            }
            if (!folder.getSyncProfile().equals(SyncProfile.DISABLED)) {
                folder.setSyncProfile(SyncProfile.DISABLED);
                nNewDisabled++;
            }
        }
        if (nNewDisabled > 0) {
            LOG.info("Disabled " + nNewDisabled + " folder for "
                    + getUsername());
        }
        return nNewDisabled;
    }

    // Permission convenience ************************************************

    /**
     * Answers if the user is allowed to read the folder contents.
     *
     * @param foInfo the folder to check
     * @return true if the user is allowed to read the folder contents
     */
    public boolean hasReadPermissions(FolderInfo foInfo) {
        Reject.ifNull(foInfo, "Folder info is null");
        return hasPermission(FolderPermission.read(foInfo));
    }

    /**
     * PFS-5966: {@link #hasReadPermissions(FolderInfo)} with the interrupted subfolders of the folder's tree given.
     *
     * @param barriers the interrupted subfolders of the tree, {@code null} for the ones the index knows
     */
    public boolean hasReadPermissions(FolderInfo foInfo, FolderInfo[] barriers) {
        Reject.ifNull(foInfo, "Folder info is null");
        return hasPermission(FolderPermission.read(foInfo), barriers);
    }

    /**
     * Answers if the user is allowed to write into the folder.
     *
     * @param foInfo the folder to check
     * @return true if the user is allowed to write into the folder.
     */
    public boolean hasWritePermissions(FolderInfo foInfo) {
        Reject.ifNull(foInfo, "Folder info is null");
        return hasPermission(FolderPermission.readWrite(foInfo));
    }

    /**
     * PFS-5510: Answers if the user is allowed to write at the addressed location - the EFFECTIVE
     * access resolves the enclosing shared subfolder (granted directly or through (nested) groups),
     * see {@link #getAllowedAccess(FolderInfo, String)}.
     *
     * @param foInfo     the addressed folder (top folder or shared subfolder)
     * @param subDirPath the addressed path relative to {@code foInfo}, may be blank
     * @return true if the user is allowed to write at the addressed location.
     */
    public boolean hasWritePermissions(FolderInfo foInfo, String subDirPath) {
        return getAllowedAccess(foInfo, subDirPath).compareTo(AccessMode.READ_WRITE) >= 0;
    }

    /**
     * PFS-5510: Answers if the user is allowed to read at the addressed location - the EFFECTIVE
     * access resolves the enclosing shared subfolder (granted directly or through (nested) groups),
     * see {@link #getAllowedAccess(FolderInfo, String)}.
     *
     * @param foInfo     the addressed folder (top folder or shared subfolder)
     * @param subDirPath the addressed path relative to {@code foInfo}, may be blank
     * @return true if the user is allowed to read at the addressed location.
     */
    public boolean hasReadPermissions(FolderInfo foInfo, String subDirPath) {
        return getAllowedAccess(foInfo, subDirPath).compareTo(AccessMode.READ) >= 0;
    }

    /**
     * PFS-5510: Like {@link #hasWritePermissions(FolderInfo, String)}, addressed by the file itself.
     *
     * @param fileInfo the addressed file/directory
     * @return true if the user is allowed to write at the file's location.
     */
    public boolean hasWritePermissions(FileInfo fileInfo) {
        Reject.ifNull(fileInfo, "FileInfo is null");
        return hasWritePermissions(fileInfo.getFolderInfo(), fileInfo.getRelativeName());
    }

    /**
     * PFS-5510: Like {@link #hasReadPermissions(FolderInfo, String)}, addressed by the file itself.
     *
     * @param fileInfo the addressed file/directory
     * @return true if the user is allowed to read at the file's location.
     */
    public boolean hasReadPermissions(FileInfo fileInfo) {
        Reject.ifNull(fileInfo, "FileInfo is null");
        return hasReadPermissions(fileInfo.getFolderInfo(), fileInfo.getRelativeName());
    }

    /**
     * Answers if the user is admin of the folder. Inheritance from the top folder and its interruption
     * (PFC-3543) are honored, but only for the folder that is passed in: a caller that holds a top
     * folder plus a path asks about the top folder here and refuses an admin of the subfolder the path
     * leads into. Such a caller wants {@link #hasAdminPermission(FolderInfo, String)}.
     *
     * @param foInfo the folder to check
     * @return true if the user is admin of the folder.
     */
    public boolean hasAdminPermission(FolderInfo foInfo) {
        Reject.ifNull(foInfo, "Folder info is null");
        return hasPermission(FolderPermission.admin(foInfo));
    }

    /**
     * PFS-5722: Answers if the user is admin at the addressed location - the EFFECTIVE access resolves
     * the enclosing shared subfolder (granted directly or through (nested) groups), see
     * {@link #getAllowedAccess(FolderInfo, String)}. The read and write checks have had this since
     * PFS-5510; without it every action that asks for ADMIN was answered by the top folder, so an
     * account invited to a subfolder alone could not create, change or remove a public link on
     * anything inside it.
     *
     * @param foInfo     the addressed folder (top folder or shared subfolder)
     * @param subDirPath the addressed path relative to {@code foInfo}, may be blank
     * @return true if the user is admin at the addressed location.
     */
    public boolean hasAdminPermission(FolderInfo foInfo, String subDirPath) {
        Reject.ifNull(foInfo, "Folder info is null");
        return getAllowedAccess(foInfo, subDirPath).compareTo(AccessMode.ADMIN) >= 0;
    }

    /**
     * PFS-5722: Like {@link #hasAdminPermission(FolderInfo, String)}, addressed by the file itself.
     *
     * @param fileInfo the addressed file/directory
     * @return true if the user is admin at the file's location.
     */
    public boolean hasAdminPermission(FileInfo fileInfo) {
        Reject.ifNull(fileInfo, "FileInfo is null");
        return hasAdminPermission(fileInfo.getFolderInfo(), fileInfo.getRelativeName());
    }

    public boolean hasTwoFactorAuthenticationToken() {
        return isNotBlank(twoFactorAuthenticationToken);
    }

    public String getTwoFactorAuthenticationToken() {
        return twoFactorAuthenticationToken;
    }

    public void setTwoFactorAuthenticationToken(final String twoFactorAuthenticationToken) {
        this.twoFactorAuthenticationToken = twoFactorAuthenticationToken;
    }

    public void setEncodedRecoveryPhrase(String encodedRecoveryPhrase) {
        this.encodedRecoveryPhrase = encodedRecoveryPhrase;
    }

    public String getEncodedRecoveryPhrase() {
        return encodedRecoveryPhrase;
    }

    /**
     * @param rpCandidate
     * @return true if the recovery phrase candidate matches the recovery phrase of the
     * account.
     */
    public boolean recoveryPhraseMatches(char[] rpCandidate) {
        return LoginUtil.matches(rpCandidate, encodedRecoveryPhrase);
    }

    /**
     * Answers if the user is owner of the folder. Like {@link #hasAdminPermission(FolderInfo)} this has
     * no path-aware overload - the addressed subfolder has to be resolved by the caller.
     *
     * @param foInfo the folder to check
     * @return true if the user is owner of the folder.
     */
    public boolean hasOwnerPermission(FolderInfo foInfo) {
        Reject.ifNull(foInfo, "Folder info is null");
        return hasPermission(FolderPermission.owner(foInfo));
    }

    /**
     * @return true if the account is on federation remote service.
     */
    public boolean isFederatedAccount() {
        return getServer() != null && getServer().isFederatedService();
    }

    /**
     * @return true if the account is used in a cluster environment.
     */
    public boolean isClusterAccount() {
        return getServer().isClusterServer();
    }

    /**
     * PF-526: Getter/Setter to mark this account as active/inactive (for registration process).
     * <p>
     * - Active: Date of activation is set.
     * - Inactive: No Date is set.
     */
    public Date getActivationDate() {
        return activated;
    }

    public void setActivationDate(Date activationDate) {
        this.activated = activationDate;
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) {
            return true;
        }

        if (!(obj instanceof Account)) {
            return false;
        }

        Account otherAccount = (Account) obj;

        return (this.oid.equals(otherAccount.oid));
    }

    @Override
    public int hashCode() {
        return oid.hashCode();
    }

    // PFS-6202: changes of this copy ******************************************

    private void markChanged(Permission permission) {
        if (loadedPermissions != null && permission instanceof FolderPermission) {
            if (changedFolders == null) {
                changedFolders = new HashMap<>();
            }
            changedFolders.merge(target(permission), 1, Integer::sum);
        }
    }

    private Map<String, Integer> changedFolders() {
        return changedFolders != null ? new HashMap<>(changedFolders) : Collections.emptyMap();
    }

    /** Called once this copy is read from the database. */
    public synchronized void markLoaded() {
        convertCollections();
        if (loadedPermissions == null) {
            loadedPermissions = nonNull(permissions);
            loadedGroups = nonNull(groups);
            loadedPassword = password;
            loadedOTP = otp;
        }
    }

    /** The one time password was stored on its own. */
    public synchronized void markOTPStored() {
        loadedOTP = otp;
    }

    /** @return whether this copy was read from the database or stored in it */
    public synchronized boolean isLoaded() {
        return loadedPermissions != null;
    }

    /** The account was deleted on purpose - this copy is never stored again, only a fresh one creates it anew. */
    public synchronized void markDeleted() {
        loadedPermissions = null;
        loadedGroups = null;
        changedFolders = null;
        deleted = true;
    }

    /** @return whether the account was deleted by this copy */
    public synchronized boolean isDeleted() {
        return deleted;
    }

    /**
     * Takes over the permissions and groups as stored by now and keeps only what this copy added or removed itself. The
     * permissions on one folder belong together: if this copy changed them, its own ones count. The same for the
     * password and the one time password - an old copy never makes a replaced or used one valid again. A copy that was
     * never loaded stays as it is.
     *
     * @param stored the account as stored now, {@code null} if it is new
     * @return to be told once the transaction has ended, whether it was committed
     */
    public synchronized Consumer<Boolean> mergeWithStored(Account stored) {
        awaitOtherStore();
        List<Permission> permissionsNow = stored != null ? nonNull(stored.permissions) : new ArrayList<>();
        List<Group> groupsNow = stored != null ? nonNull(stored.groups) : new ArrayList<>();
        Map<String, Integer> foldersStored = changedFolders();
        if (loadedPermissions != null) {
            permissions = new CopyOnWriteArrayList<>(withChanges(permissionsNow, permissions, loadedPermissions,
                foldersStored.keySet(), Account::target, Permission::getId));
            groups = new CopyOnWriteArrayList<>(
                withChanges(groupsNow, groups, loadedGroups, Set.of(), Group::getOID, Group::getOID));
            loadedPermissions = permissionsNow;
            loadedGroups = groupsNow;
            if (stored != null) {
                takeOverSecrets(stored);
            }
        }
        List<Permission> permissionsStored = new ArrayList<>(permissions);
        List<Group> groupsStored = new ArrayList<>(groups);
        String passwordStored = password;
        String otpStored = otp;
        return committed -> {
            synchronized (this) {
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
                notifyAll();
            }
        };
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
                wait(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(this + ": Interrupted while waiting for another store", e);
            }
            remaining = end - System.currentTimeMillis();
        }
        storing = Thread.currentThread();
    }

    private void takeOverSecrets(Account stored) {
        if (Objects.equals(password, loadedPassword) && !Objects.equals(password, stored.password)) {
            password = stored.password;
            setPasswordChangeRequired(stored.isPasswordChangeRequired());
        }
        if (Objects.equals(otp, loadedOTP)) {
            otp = stored.otp;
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
        groups.forEach(Group::convertCollections);
    }

    /**
     * Does to another copy what this one changed on its permissions and groups since it was loaded - and takes over
     * the others, as {@link #mergeWithStored(Account)}.
     *
     * @return to be told once the other copy is stored, whether it was committed
     */
    public synchronized Consumer<Boolean> applyChangesTo(Account current) {
        Reject.ifFalse(isLoaded(), this + ": Not loaded, its changes are unknown");
        Consumer<Boolean> stored = mergeWithStored(current);
        current.permissions = new CopyOnWriteArrayList<>(permissions);
        current.groups = new CopyOnWriteArrayList<>(groups);
        return stored;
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

    public synchronized void convertCollections() {
        if (!(permissions instanceof CopyOnWriteArrayList<?>)) {
            permissions = new CopyOnWriteArrayList<>(
                    permissions);
        }

        if (!(groups instanceof CopyOnWriteArrayList<?>)) {
            groups = new CopyOnWriteArrayList<>(groups);
            for (Group group : groups) {
                group.convertCollections();
            }
        }

        if (!(computers instanceof CopyOnWriteArrayList<?>)) {
            computers = new CopyOnWriteArrayList<>(
                    computers);
        }

        if (!(licenseKeyFileList instanceof CopyOnWriteArrayList<?>)) {
            licenseKeyFileList = new CopyOnWriteArrayList<>(
                    licenseKeyFileList);
        }

        if (!(licenseKeyFiles instanceof CopyOnWriteArrayList<?>)) {
            licenseKeyFiles = new CopyOnWriteArrayList<>(
                    licenseKeyFiles);
        }

        if (!(emails instanceof CopyOnWriteArrayList<?>)) {
            emails = new CopyOnWriteArrayList<>(emails);
        }

        if (!(tokens instanceof ConcurrentHashMap<?, ?>)) {
            tokens = new ConcurrentHashMap<>(tokens);
        }
    }

    public void migrate() {
        if (permissions == null) {
            permissions = new CopyOnWriteArrayList<>();
        }
        if (groups == null) {
            groups = new CopyOnWriteArrayList<>();
        }
        if (computers == null) {
            computers = new CopyOnWriteArrayList<>();
        }
        if (licenseKeyFileList == null) {
            licenseKeyFileList = new CopyOnWriteArrayList<>();
        }
        if (licenseKeyFiles == null) {
            licenseKeyFiles = new CopyOnWriteArrayList<>();
        }
        if (emails == null) {
            emails = new CopyOnWriteArrayList<>();
        }
        if (tokens == null) {
            tokens = new ConcurrentHashMap<>();
        }
        if (server != null) {
            server.migrateId();
        }
    }

    private void writeObject(java.io.ObjectOutputStream stream)
            throws IOException {
        licenseKeyFiles = new CopyOnWriteArrayList<String>(licenseKeyFileList);
        stream.defaultWriteObject();
    }

    private void readObject(java.io.ObjectInputStream stream)
            throws IOException, ClassNotFoundException {
        stream.defaultReadObject();
        if (oid == null) {
            // Migration.
            oid = IdGenerator.makeId();
        }
        if (groups == null) {
            groups = new CopyOnWriteArrayList<>();
        }
        if (emails == null) {
            emails = new CopyOnWriteArrayList<>();
        }
        if (tokens == null) {
            tokens = new ConcurrentHashMap<>();
        }
    }

    @Override
    public void initFromD2D(AbstractMessage mesg) {
        if (mesg instanceof AccountInfoProto.AccountInfo) {
            AccountInfoProto.AccountInfo proto = (AccountInfoProto.AccountInfo) mesg;
            this.oid = proto.getId();
            this.agreedToSVersion = (int) proto.getTosVersion();
            this.username = proto.getUsername();
            this.firstname = proto.getFirstname();
            this.surname = proto.getSurname();
            this.telephone = proto.getTelephone();
            this.emails = new CopyOnWriteArrayList<String>();
            this.emails.addAll(proto.getEmailsList());
            this.organizationOID = proto.getOrganizationId();
            this.permissions = new CopyOnWriteArrayList<Permission>();
            for (PermissionInfoProto.PermissionInfo permissionInfoProto : proto.getPermissionInfosList()) {
                switch (permissionInfoProto.getPermissionType()) {
                    case ADMIN:
                        this.permissions.add(new AdminPermission(permissionInfoProto));
                        break;
                    case CHANGE_PREFERENCES:
                        this.permissions.add(new ChangePreferencesPermission(permissionInfoProto));
                        break;
                    case CHANGE_TRANSFER_MODE:
                        this.permissions.add(new ChangeTransferModePermission(permissionInfoProto));
                        break;
                    case COMPUTERS_APP:
                        this.permissions.add(new ComputersAppPermission(permissionInfoProto));
                        break;
                    case CONFIG_APP:
                        this.permissions.add(new ConfigAppPermission(permissionInfoProto));
                        break;
                    case FOLDER_ADMIN:
                        this.permissions.add(new FolderAdminPermission(permissionInfoProto));
                        break;
                    case FOLDER_CREATE:
                        this.permissions.add(new FolderCreatePermission(permissionInfoProto));
                        break;
                    case FOLDER_OWNER:
                        this.permissions.add(new FolderOwnerPermission(permissionInfoProto));
                        break;
                    case FOLDER_READ:
                        this.permissions.add(new FolderReadPermission(permissionInfoProto));
                        break;
                    case FOLDER_READ_WRITE:
                        this.permissions.add(new FolderReadWritePermission(permissionInfoProto));
                        break;
                    case FOLDER_REMOVE:
                        this.permissions.add(new FolderRemovePermission(permissionInfoProto));
                        break;
                    case GROUP_ADMIN:
                        this.permissions.add(new GroupAdminPermission(permissionInfoProto));
                        break;
                    case ORGANIZATION_ADMIN:
                        this.permissions.add(new OrganizationAdminPermission(permissionInfoProto));
                        break;
                    case ORGANIZATION_CREATE:
                        this.permissions.add(new OrganizationCreatePermission(permissionInfoProto));
                        break;
                    case SYSTEM_SETTINGS:
                        this.permissions.add(new SystemSettingsPermission(permissionInfoProto));
                        break;
                    case UNRECOGNIZED:
                        break;
                    default:
                        break;
                }
            }
        }
    }

    /**
     * toD2D
     * Convert to D2D message
     *
     * @return Converted D2D message
     * @author Christian Oberdörfer <oberdoerfer@powerfolder.com>
     **/

    @Override
    public AbstractMessage toD2D() {
        AccountInfoProto.AccountInfo.Builder builder = AccountInfoProto.AccountInfo.newBuilder();
        builder.setClazzName("AccountInfo");
        if (this.oid != null) builder.setId(this.oid);
        builder.setTosVersion(this.agreedToSVersion);
        if (this.username != null) builder.setUsername(this.username);
        builder.setDisplayName(this.getDisplayName());
        if (this.firstname != null) builder.setFirstname(this.firstname);
        if (this.surname != null) builder.setSurname(this.surname);
        if (this.telephone != null) builder.setTelephone(this.telephone);
        for (String email : this.getEmails()) {
            builder.addEmails(email);
        }
        if (this.organizationOID != null) builder.setOrganizationId(this.organizationOID);
        for (Group group: this.groups) {
            builder.addGroupInfos((GroupInfoProto.GroupInfo) group.toD2D());
        }
        for (Permission permission : this.permissions) {
            // Since the different permission classes do not have one common superclass we have to decide for each class separately
            if (permission instanceof FolderPermission) {
                builder.addPermissionInfos((PermissionInfoProto.PermissionInfo) ((FolderPermission) permission).toD2D());
            } else if (permission instanceof GroupAdminPermission) {
                builder.addPermissionInfos((PermissionInfoProto.PermissionInfo) ((GroupAdminPermission) permission).toD2D());
            } else if (permission instanceof OrganizationAdminPermission) {
                builder.addPermissionInfos((PermissionInfoProto.PermissionInfo) ((OrganizationAdminPermission) permission).toD2D());
            } else if (permission instanceof SingletonPermission) {
                builder.addPermissionInfos((PermissionInfoProto.PermissionInfo) ((SingletonPermission) permission).toD2D());
            }
        }
        return builder.build();
    }

    public String getETHAddress() {
        try {
            if (!getJSONObject().has("ethAddress")) {
                return null;
            }
            return getJSONObject().getString("ethAddress");
        } catch (JSONException e) {
            LOG.warning(e.toString());
            return null;
        }
    }

    public void setETHAddress(String ethAddress) {
        JSONObject jsonObject = getJSONObject();
        if (StringUtils.isNotBlank(ethAddress)) {
            try {
                jsonObject.put("ethAddress", ethAddress);
            } catch (JSONException e) {
                LOG.warning(e.toString());
            }
        } else {
            jsonObject.remove("ethAddress");
        }
        setJSONObject(jsonObject);
    }

    @Override
    public void setCreatedNowBy(Account caller) {
        this.auditFields().setCreatedNowBy(caller);
    }

    @Override
    public void setModifiedNowBy(Account caller) {
        this.auditFields().setModifiedNowBy(caller);
    }

    private AuditFields auditFields() {
        if (this.auditFields == null) {
            this.auditFields = new AuditFields();
        }
        return auditFields;
    }
}
