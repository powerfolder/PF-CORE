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

import de.dal33t.powerfolder.light.AccountInfo;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.light.ServerInfo;
import de.dal33t.powerfolder.util.*;
import org.hibernate.annotations.Cache;
import org.hibernate.annotations.*;

import javax.persistence.Entity;
import javax.persistence.Index;
import javax.persistence.Table;
import javax.persistence.*;
import java.io.Serializable;
import java.nio.ByteBuffer;
import java.util.Date;

/**
 * PFC-2548: Device token/keys for authentication.
 *
 * @author <a href="mailto:sprajc@powerfolder.com">Christian Sprajc</a>
 */
@Entity
@Table(name = "Token", indexes = {
    @Index(name = "IDX_TOKEN_AOID", columnList = AccountInfo.PROPERTYNAME_OID),
    @Index(name = "IDX_TOKEN_VALID_TO", columnList = Token.PROPERTYNAME_VALID_TO)
})
@Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
public class Token implements Serializable {

    private static final long serialVersionUID = 100L;

    public static final int TOKEN_VERSION = 1;
    private static final char SEPARATOR = '-';

    public static final String PROPERTYNAME_ID = "id";
    public static final String PROPERTYNAME_SECRET = "secrect";

    public static final String PROPERTYNAME_REVOKED = "revoked";
    public static final String PROPERTYNAME_VALID_TO = "validTo";
    public static final String PROPERTYNAME_NODE_INFO = "nodeInfo";
    public static final String PROPERTYNAME_ACCOUNT_INFO = "accountInfo";
    public static final String PROPERTYNAME_SERVICE_INFO = "serviceInfo";
    public static final String PROPERTYNAME_NOTES = "notes";

    // PFC-2455: 1 Minute
    private static final long REQUEST_TOKEN_TIMEOUT = 1000L * 60;
    // 1337 Years valid if not removed/revoked
    private static final long SERVICE_TOKEN_TIMEOUT = 1000L * 60 * 60 * 24 * 365 * 1337;
    // PF-881
    private static final long MERGE_TOKEN_TIMEOUT = 1000L * 60 * 60 * 12;
    //24h
    private static final long CLOSE_ACCOUNT_TOKEN_TIMEOUT = 1000L * 60 * 60 * 24;
    private static final long ADD_EMAIL_TOKEN_TIMEOUT = 1000L * 60 * 60 * 12;
    // PFS-2296: 1 year — an expired link is recoverable: "forgot password" on an unactivated
    // account re-sends the welcome mail with a fresh registration token.
    private static final long ACCOUNT_REGISTER_TIMEOUT = 1000L * 60 * 60 * 24 * 365;
    // PF-895: 1 day:
    private static final long OAUTH_ACCESS_TOKEN_VALIDITY = 1000L * 60 * 60 * 24;
    // INT-1829: 1 year - used to be the 1337 years of a service token
    private static final long OAUTH_REFRESH_TOKEN_VALIDITY = 1000L * 60 * 60 * 24 * 365;
    // INT-1836: OAuth2 authorization codes are short-lived and single-use
    private static final long OAUTH_CODE_TIMEOUT = 1000L * 60;
    // PF-615: OCM
    private static final long OCM_TOKEN_TIMEOUT = 1000L * 60 * 30;
    // Password-reset links: single-use and short-lived (OWASP Forgot Password recommendation)
    private static final long PASSWORD_RESET_TOKEN_TIMEOUT = 1000L * 60 * 30;
    // Initial "set your password" links from welcome/registration mails are often opened much later
    private static final long INITIAL_PASSWORD_TOKEN_TIMEOUT = 1000L * 60 * 60 * 24;
    // PFS-5665: "set your password" links in migration mails — users may react weeks after the batch mailing
    private static final long MIGRATION_PASSWORD_TOKEN_TIMEOUT = 1000L * 60 * 60 * 24 * 28;

    public static final String NOTES_PASSWORD_RESET_PREFIX = "password_reset:";
    /** INT-1987: merge and add-email verification tokens, see {@link #newVerificationToken(String, long)}. */
    public static final String NOTES_VERIFICATION_PREFIX = "verification:";
    public static final String NOTES_OAUTH_CODE_PREFIX = "oauth_code:";
    public static final String NOTES_WOPI_PREFIX = "wopi:";
    // INT-1902: the file name comes last, so it may contain the separator
    private static final String WOPI_SEPARATOR = "\n";
    /** INT-1902: positions in {@link #getWOPIBinding()}. */
    public static final int WOPI_ACCOUNT = 0, WOPI_LINK = 1, WOPI_FOLDER = 2, WOPI_CAN_WRITE = 3,
        WOPI_LINK_PASSWORD = 4, WOPI_FILE = 5;
    /** Length of the notes column. */
    public static final int NOTES_MAX_LENGTH = 1024;

    /** PFC-3577: Second notes line of an MCP token, followed by the OAuth2 client ID. */
    public static final String NOTES_MCP_PREFIX = "mcp:";

    /** Kind (first notes line) of an OAuth access token, legacy and MCP. */
    public static final String NOTES_ACCESS_TOKEN = "access_token";
    /** Kind (first notes line) of an OAuth refresh token, legacy and MCP. */
    public static final String NOTES_REFRESH_TOKEN = "refresh_token";

    @Id
    private String id;
    private String secrect;

    private boolean revoked;
    private Date validTo;

    @ManyToOne
    @JoinColumn(name = "nodeInfo_id")
    private MemberInfo nodeInfo;

    @Embedded
    @Fetch(FetchMode.JOIN)
    private AccountInfo accountInfo;

    @ManyToOne
    @JoinColumn(name = "serviceInfo_id")
    private ServerInfo serviceInfo;

    @Column(length = NOTES_MAX_LENGTH)
    private String notes;

    private Token() {
        // For hibernate
    }

    public static Token newRequestToken(ServerInfo fedService) {
        Reject.ifNull(fedService, "Service null");
        Reject.ifFalse(fedService.isFederatedService(),
                "Not a federation service");
        Date validTo = new Date(System.currentTimeMillis() + REQUEST_TOKEN_TIMEOUT);
        return new Token(validTo, fedService, null, null);
    }

    /**
     * PFS-2296
     */
    public static Token newRegistrationToken(AccountInfo aInfo) {
        Reject.ifNull(aInfo, "Account info null");
        Date validTo = new Date(
                System.currentTimeMillis() + ACCOUNT_REGISTER_TIMEOUT);
        return new Token(validTo, null, aInfo, null);
    }

    public static Token newAccessToken(long validMS, AccountInfo aInfo) {
        return newAccessToken(validMS, aInfo, null);
    }

    public static Token newAccessToken(long validMS, AccountInfo aInfo,
                                       MemberInfo mInfo) {
        Reject.ifFalse(validMS > 0, "Invalid time");
        Reject.ifNull(aInfo, "Account info null");
        Date validTo = new Date(System.currentTimeMillis() + validMS);
        return new Token(validTo, null, aInfo, mInfo);
    }

    public static Token newAccessToken(AccountInfo aInfo,
                                       ServerInfo fedService) {
        Reject.ifNull(aInfo, "Account info null");
        Reject.ifNull(fedService, "Service null");
        Reject.ifFalse(fedService.isFederatedService(),
                "Not a federation service");
        Date validTo = new Date(
                System.currentTimeMillis() + SERVICE_TOKEN_TIMEOUT);
        return new Token(validTo, fedService, aInfo, null);
    }

    /**
     * INT-1987: confirms the merge of another account via the link in the mail to its address. See
     * {@link #newVerificationToken(String, long)}.
     *
     * @param accountOID the OID of the account that initiated the merge.
     */
    public static Token newMergeToken(String accountOID) {
        return newVerificationToken(accountOID, MERGE_TOKEN_TIMEOUT);
    }

    public static Token newCloseAccountToken(AccountInfo aInfo) {
        Token token = newAccessToken(CLOSE_ACCOUNT_TOKEN_TIMEOUT, aInfo);
        return token;
    }

    /**
     * INT-1987: confirms an added e-mail address via the link in the mail to it. See
     * {@link #newVerificationToken(String, long)}.
     *
     * @param accountOID the OID of the account the address is added to.
     */
    public static Token newAddEmailToken(String accountOID) {
        return newVerificationToken(accountOID, ADD_EMAIL_TOKEN_TIMEOUT);
    }

    /**
     * INT-1987: its secret goes into a mail and proves access to that mailbox. Like a password reset it carries NO
     * accountInfo, so the secret never logs in; the account is bound via the notes.
     */
    private static Token newVerificationToken(String accountOID, long timeout) {
        return newAccountBoundToken(NOTES_VERIFICATION_PREFIX, accountOID, timeout);
    }

    /**
     * INT-1987: the OID of the account a merge or add-email verification token is bound to, or null if this is no
     * such token.
     */
    public String getVerificationAccountOID() {
        return getBoundAccountOID(NOTES_VERIFICATION_PREFIX);
    }

    /**
     * A single-use token authorizing a password reset for one account — the "forgot password" entry
     * point (30 minutes). Deliberately carries NO accountInfo: every token authentication path
     * requires accountInfo, so a leaked reset link can never be used to log in. The account is bound
     * via the notes instead.
     *
     * @param accountOID the OID of the account whose password may be reset.
     */
    public static Token newPasswordResetToken(String accountOID) {
        return newPasswordResetToken(accountOID, PASSWORD_RESET_TOKEN_TIMEOUT);
    }

    /**
     * Entry point 2: "set your initial password" links in welcome/registration mails (24 hours).
     */
    public static Token newInitialPasswordToken(String accountOID) {
        return newPasswordResetToken(accountOID, INITIAL_PASSWORD_TOKEN_TIMEOUT);
    }

    /**
     * PFS-5665, entry point 3: "set your password" links in migration mails (4 weeks — users may
     * react weeks after the batch mailing).
     */
    public static Token newAfterMigrationPasswordToken(String accountOID) {
        return newPasswordResetToken(accountOID, MIGRATION_PASSWORD_TOKEN_TIMEOUT);
    }

    private static Token newPasswordResetToken(String accountOID, long timeout) {
        return newAccountBoundToken(NOTES_PASSWORD_RESET_PREFIX, accountOID, timeout);
    }

    /**
     * INT-1987: a token WITHOUT accountInfo - its secret never logs in. The account is bound via the notes, see
     * {@link #getBoundAccountOID(String)}.
     */
    private static Token newAccountBoundToken(String notesPrefix, String accountOID, long timeout) {
        Reject.ifBlank(accountOID, "Account OID");
        Token token = new Token(new Date(System.currentTimeMillis() + timeout), null, null, null);
        token.setNotes(notesPrefix + accountOID);
        return token;
    }

    /** @return the OID of the account this token is bound to with the notes prefix, or null. */
    private String getBoundAccountOID(String notesPrefix) {
        if (notes == null || !notes.startsWith(notesPrefix)) {
            return null;
        }
        return notes.substring(notesPrefix.length());
    }

    public boolean isPasswordReset() {
        return notes != null && notes.startsWith(NOTES_PASSWORD_RESET_PREFIX);
    }

    /**
     * @return the OID of the account this password-reset token is bound to, or null if this is no
     *         password-reset token.
     */
    public String getPasswordResetAccountOID() {
        return getBoundAccountOID(NOTES_PASSWORD_RESET_PREFIX);
    }

    /**
     * An OAuth access token to access a protected resource.
     *
     * @param aInfo The account this token belongs to.
     * @return The access token.
     */
    public static Token newOAuthAccessToken(AccountInfo aInfo) {

        Token token = newAccessToken(OAUTH_ACCESS_TOKEN_VALIDITY, aInfo);
        token.setNotes(NOTES_ACCESS_TOKEN);
        return token;
    }

    /**
     * A refresh token (1 year) to get a new valid OAuth access token.
     *
     * @param aInfo
     * @return The refresh token.
     */
    public static Token newOAuthRefreshToken(AccountInfo aInfo) {

        Token token = newAccessToken(OAUTH_REFRESH_TOKEN_VALIDITY, aInfo);
        token.setNotes(NOTES_REFRESH_TOKEN);
        return token;
    }

    public static Token newMCPAccessToken(long validMS, AccountInfo aInfo, String clientId) {
        return newMCPToken(validMS, aInfo, clientId, NOTES_ACCESS_TOKEN);
    }

    public static Token newMCPRefreshToken(long validMS, AccountInfo aInfo, String clientId) {
        return newMCPToken(validMS, aInfo, clientId, NOTES_REFRESH_TOKEN);
    }

    /** INT-2077: With a fixed end - a duration counts from the creation of the token, a little later each time. */
    public static Token newMCPRefreshToken(Date validTo, AccountInfo aInfo, String clientId) {
        Reject.ifNull(validTo, "ValidTo");
        Reject.ifNull(aInfo, "Account info null");
        return asMCPToken(new Token(new Date(validTo.getTime()), null, aInfo, null), clientId, NOTES_REFRESH_TOKEN);
    }

    /**
     * PFC-3577: Notes of an MCP token are two lines: the kind ({@link #NOTES_ACCESS_TOKEN} or
     * {@link #NOTES_REFRESH_TOKEN}), then {@link #NOTES_MCP_PREFIX} + client ID. Further lines (e.g.
     * {@link #addNotesWithDate}) are informational only.
     */
    private static Token newMCPToken(long validMS, AccountInfo aInfo, String clientId, String kind) {
        return asMCPToken(newAccessToken(validMS, aInfo), clientId, kind);
    }

    private static Token asMCPToken(Token token, String clientId, String kind) {
        Reject.ifBlank(clientId, "Client ID");
        token.setNotes(kind + "\n" + NOTES_MCP_PREFIX + clientId);
        return token;
    }

    /**
     * INT-1836: A single-use OAuth2 authorization code (60 seconds). Like a password-reset token it carries NO
     * accountInfo, so it can never be used to log in; account, client ID and redirect URI are bound via the notes.
     */
    public static Token newOAuthCode(String accountOID, String clientID, String redirectURI) {
        Reject.ifFalse(isOAuthCodeBindable(accountOID, clientID, redirectURI), "OAuth code binding invalid");
        Token token = new Token(new Date(System.currentTimeMillis() + OAUTH_CODE_TIMEOUT), null, null, null);
        token.setNotes(oAuthCodeNotes(accountOID, clientID, redirectURI));
        return token;
    }

    /**
     * @return true if an OAuth2 authorization code can be bound to these values: none blank, no line break in
     *         account OID or client ID, and all of it fits into the notes.
     */
    public static boolean isOAuthCodeBindable(String accountOID, String clientID, String redirectURI) {
        return StringUtils.isNotBlank(accountOID) && StringUtils.isNotBlank(clientID)
            && StringUtils.isNotBlank(redirectURI) && (accountOID + clientID).indexOf('\n') < 0
            && oAuthCodeNotes(accountOID, clientID, redirectURI).length() <= NOTES_MAX_LENGTH;
    }

    private static String oAuthCodeNotes(String accountOID, String clientID, String redirectURI) {
        return NOTES_OAUTH_CODE_PREFIX + accountOID + "\n" + clientID + "\n" + redirectURI;
    }

    /**
     * @return the OID of the account this OAuth2 authorization code is bound to, or null if this is no such code.
     */
    public String getOAuthCodeAccountOID() {
        String[] binding = getOAuthCodeBinding();
        return binding != null ? binding[0] : null;
    }

    /**
     * @return true if this is an OAuth2 authorization code issued to exactly this client ID and redirect URI.
     */
    public boolean isOAuthCodeFor(String clientID, String redirectURI) {
        String[] binding = getOAuthCodeBinding();
        return binding != null && binding[1].equals(clientID) && binding[2].equals(redirectURI);
    }

    private String[] getOAuthCodeBinding() {
        if (accountInfo != null || notes == null || !notes.startsWith(NOTES_OAUTH_CODE_PREFIX)) {
            return null;
        }
        String[] binding = notes.substring(NOTES_OAUTH_CODE_PREFIX.length()).split("\n", 3);
        return binding.length == 3 ? binding : null;
    }

    /**
     * INT-1902: A WOPI access token for one file. Like an OAuth code it carries NO accountInfo, so it can never be
     * used to log in; account (blank for a link visitor), file link with its password fingerprint, folder, file and
     * write right are bound via notes.
     *
     * @throws IllegalArgumentException if the binding does not fit into the notes ({@link #NOTES_MAX_LENGTH}).
     */
    public static Token newWOPIToken(long validMS, String accountOID, String fileLinkID, String linkPassword,
        String folderID, String relativeName, boolean canWrite)
    {
        Reject.ifFalse(validMS > 0, "Invalid time");
        Reject.ifBlank(folderID, "Folder ID");
        Reject.ifBlank(relativeName, "Relative name");
        Reject.ifTrue(StringUtils.isBlank(accountOID) && StringUtils.isBlank(fileLinkID), "Neither account nor link");
        String notes = NOTES_WOPI_PREFIX + String.join(WOPI_SEPARATOR, accountOID == null ? "" : accountOID,
            fileLinkID == null ? "" : fileLinkID, folderID, String.valueOf(canWrite),
            linkPassword == null ? "" : linkPassword, relativeName);
        Reject.ifTrue(notes.length() > NOTES_MAX_LENGTH, "File name too long for a WOPI token");
        Token token = new Token(new Date(System.currentTimeMillis() + validMS), null, null, null);
        token.setNotes(notes);
        return token;
    }

    /**
     * @return the binding of this WOPI token, indexed by {@link #WOPI_ACCOUNT} ... {@link #WOPI_FILE} (account, link
     *         and link password may be empty), or null if this is no WOPI token.
     */
    /** @return how the notes of every WOPI token of the account start. */
    public static String getWOPINotesPrefix(String accountOID) {
        return NOTES_WOPI_PREFIX + accountOID + WOPI_SEPARATOR;
    }

    public String[] getWOPIBinding() {
        if (accountInfo != null || notes == null || !notes.startsWith(NOTES_WOPI_PREFIX)) {
            return null;
        }
        String[] binding = notes.substring(NOTES_WOPI_PREFIX.length()).split(WOPI_SEPARATOR, WOPI_FILE + 1);
        return binding.length == WOPI_FILE + 1 ? binding : null;
    }

    /**
     * Constructs and prepares a new token.
     *
     * @param validTo mandatory expiration date.
     * @param sInfo   optional federation service information
     * @param aInfo   optional account information
     * @param mInfo   optional device information
     */
    private Token(Date validTo, ServerInfo sInfo, AccountInfo aInfo, MemberInfo mInfo) {
        Reject.ifNull(validTo, "Validto is null");
        this.serviceInfo = sInfo;
        this.accountInfo = aInfo;
        this.nodeInfo = mInfo;
        this.id = TOKEN_VERSION + IdGenerator.makeId();
        this.validTo = validTo;
        Reject.ifTrue(isExpired(), "Unable to create expired token");
    }

    /**
     * @return the client secret (token), which can be used for authentication.
     */
    public String generateSecret() {
        Reject.ifTrue(hasSecret(), "Token secret already generated");
        Reject.ifTrue(isRevoked(), "Token already revoked");
        String clientSecret = newSecret(id, validTo);
        Reject.ifTrue(isExpired(clientSecret), "Token already expired");
        String hasedSalted = LoginUtil.hashAndSalt(clientSecret);
        // Permanently known to the server:
        secrect = hasedSalted;
        return clientSecret;
    }

    /**
     * Tests if the secret token candidate matches this token. Does NOT check
     * validity or revoked status.
     *
     * @param secretCandiate
     * @return true if the given candidate secret matches this token.
     */
    public boolean matches(String secretCandiate) {
        return matchesSecret(id, secrect, secretCandiate);
    }

    /**
     * The final and full check if the secret can be used for authentication.
     * Checks: expiration date, revoke state, matching with db secret.
     *
     * @param secretCandiate
     * @return true if
     */
    public boolean validate(String secretCandiate) {
        return !isExpired(secretCandiate) && isValid()
                && matches(secretCandiate);
    }

    /**
     * INT-1902: {@link #validate(String)} that remembers a correct secret for a while ({@link LoginUtil#matchesCached})
     * - for a token checked on every request of a session. Expiry and revocation are checked every time.
     */
    public boolean validateCached(String secretCandidate) {
        return !isExpired(secretCandidate) && isValid() && getId().equals(extractId(secretCandidate))
            && LoginUtil.matchesCached(secretCandidate, secrect);
    }

    public boolean isValid() {
        return hasSecret() && !revoked && !isExpired();
    }

    public boolean hasSecret() {
        return StringUtils.isNotBlank(secrect);
    }

    public boolean isExpired() {
        return System.currentTimeMillis() > validTo.getTime();
    }

    public String getId() {
        return id;
    }

    public String getSecret() {
        return secrect;
    }

    public boolean isRevoked() {
        return revoked;
    }

    public void revoke() {
        this.revoked = true;
    }

    public Date getValidTo() {
        return validTo;
    }

    /**
     * INT-1829: Shortens the lifetime to at most maxMS from now. Never extends it. The expiry encoded in an already
     * generated secret stays, the stored one rules.
     *
     * @return true if the expiry was lowered.
     */
    public boolean capValidTo(long maxMS) {
        Reject.ifFalse(maxMS > 0, "Invalid time");
        long latest = System.currentTimeMillis() + maxMS;
        if (validTo.getTime() <= latest) {
            return false;
        }
        validTo = new Date(latest);
        return true;
    }

    public MemberInfo getNodeInfo() {
        return nodeInfo;
    }

    public AccountInfo getAccountInfo() {
        return accountInfo;
    }

    public ServerInfo getServiceInfo() {
        return serviceInfo;
    }

    public String getNotes() {
        return notes;
    }

    public void setNotes(String notes) {
        this.notes = notes;
    }

    /**
     * Adds a line of info with the current date to the notes.
     *
     * @param infoText
     */
    public void addNotesWithDate(String infoText) {
        if (StringUtils.isBlank(infoText)) {
            return;
        }
        String infoLine = Format.formatDateCanonical(new Date());
        infoLine += ": ";
        infoLine += infoText;
        if (StringUtils.isBlank(notes)) {
            setNotes(infoLine);
        } else {
            setNotes(notes + "\n" + infoLine);
        }
    }

    public boolean isWebDAV() {
        return notes != null && notes.toLowerCase().contains("webdav");
    }

    public void setWebDAV() {
        notes = "webdav";
    }

    public boolean isAndroid() {
        return notes != null && notes.toLowerCase().contains("android");
    }

    public void setAndroid() {
        notes = "android";
    }

    public boolean isMCP() {
        return getMCPClientId() != null;
    }

    public String getMCPClientId() {
        return mcpClientIdOf(notes);
    }

    /** PFS-6231: The MCP client ID in the notes of a token, null if none - also for a query of the notes only. */
    public static String mcpClientIdOf(String notes) {
        if (StringUtils.isBlank(notes)) {
            return null;
        }
        for (String line : notes.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(NOTES_MCP_PREFIX)) {
                String clientId = trimmed.substring(NOTES_MCP_PREFIX.length()).trim();
                return StringUtils.isBlank(clientId) ? null : clientId;
            }
        }
        return null;
    }

    /** @return true if this is an MCP token whose kind (first notes line) is {@link #NOTES_REFRESH_TOKEN}. */
    public boolean isMCPRefreshToken() {
        if (!isMCP()) {
            return false;
        }
        int eol = notes.indexOf('\n');
        return NOTES_REFRESH_TOKEN.equals((eol < 0 ? notes : notes.substring(0, eol)).trim());
    }

    // Static helper **********************************************************

    /**
     * PFC-3577: Plain secret of a token or OAuth2 auth code: the entity ID, {@link #SEPARATOR} and a random part
     * encoding validTo. Only its salted hash is stored.
     */
    static String newSecret(String id, Date validTo) {
        return id + SEPARATOR + generate(validTo);
    }

    /**
     * PFC-3577: Whether the candidate carries this ID and matches the stored salted hash. Does NOT check expiry.
     */
    static boolean matchesSecret(String id, String hash, String candidate) {
        if (StringUtils.isBlank(candidate) || StringUtils.isBlank(hash)) {
            return false;
        }
        if (!id.equals(extractId(candidate))) {
            return false;
        }
        return LoginUtil.matches(candidate.toCharArray(), hash);
    }

    public static String extractId(String secret) {
        if (StringUtils.isBlank(secret)) {
            return null;
        }
        int i = secret.lastIndexOf(SEPARATOR);
        if (i >= 0) {
            return secret.substring(0, i);
        }
        return null;
    }

    /**
     * @param validTo
     * @return an unique token string with encoded expiration time.
     */
    public static String generate(Date validTo) {
        Reject.ifNull(validTo, "ValidTo");
        ByteBuffer buffer = ByteBuffer.allocate(8);
        buffer.putLong(validTo.getTime());
        byte[] vArr = buffer.array();

        byte[] b1 = IdGenerator.makeIdBytes();
        byte[] b2 = IdGenerator.makeIdBytes();

        byte[] otpArr = new byte[vArr.length + b1.length + b2.length];

        System.arraycopy(vArr, 0, otpArr, 0, vArr.length);
        System.arraycopy(b1, 0, otpArr, vArr.length, b1.length);
        System.arraycopy(b2, 0, otpArr, vArr.length + b1.length, b2.length);

        String otp = Base58.encode(otpArr);
        return otp;
    }

    /**
     * Validates a token string against expiration time. Note: Does NOT validate
     * a token secret / full token!
     *
     * @param tokenString
     * @return if the token string is (still) valid
     */
    public static boolean looksLikeToken(char[] input) {
        if (input == null || input.length < 10) {
            return false;
        }
        for (char c : input) {
            if (c == SEPARATOR) {
                return true;
            }
        }
        return false;
    }

    public static boolean isExpired(String tokenString) {
        return System.currentTimeMillis() > getValidTo(tokenString);
    }

    /**
     * INT-1829: Whether a client should request a fresh token instead of this one: expired, expiring within
     * renewBeforeMS, or encoding an expiry more than maxMS ahead (issued before the server capped lifetimes).
     */
    public static boolean isDueForRenewal(String tokenString, long renewBeforeMS, long maxMS) {
        long validTo = getValidTo(tokenString);
        if (validTo == Long.MIN_VALUE) {
            return true;
        }
        long remaining = validTo - System.currentTimeMillis();
        return remaining < renewBeforeMS || remaining > maxMS;
    }

    /**
     * @return the expiry encoded in a token secret (ms), or {@link Long#MIN_VALUE} if not decodable. Does NOT
     *         validate the secret.
     */
    public static long getValidTo(String tokenString) {
        if (StringUtils.isBlank(tokenString)) {
            return Long.MIN_VALUE;
        }
        int i = tokenString.lastIndexOf(SEPARATOR);
        if (i >= 0) {
            tokenString = tokenString.substring(i + 1);
        }
        byte[] otpArr;
        try {
            otpArr = Base58.decode(tokenString);
        } catch (Exception e) {
            // Illegal OTP
            return Long.MIN_VALUE;
        }
        if (otpArr.length < 8) {
            return Long.MIN_VALUE;
        }
        try {
            ByteBuffer buffer = ByteBuffer.allocate(8);
            buffer.put(otpArr, 0, 8);
            buffer.flip();// need flip
            return buffer.getLong();
        } catch (Exception e) {
            return Long.MIN_VALUE;
        }
    }

    @Override
    public String toString() {
        return "Token [id=" + id
                + ", account=" + accountInfo
                + ", device=" + nodeInfo
                + ", service=" + serviceInfo
                + ", validTo=" + validTo
                + ", revoked=" + revoked
                + ", secrect=" + secrect
                + "]";
    }
}
