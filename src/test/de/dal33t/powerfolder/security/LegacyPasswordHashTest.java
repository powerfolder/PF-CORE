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

import de.dal33t.powerfolder.util.IdGenerator;
import de.dal33t.powerfolder.util.LoginUtil;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * INT-1829: new passwords are always Argon2id, legacy MD5 / SHA-256 hashes stay verifiable, and an account that has
 * to replace its password keeps that mark until a new password is set.
 */
public class LegacyPasswordHashTest {

    private static final String PASSWORD = "Legacy-Secret1";

    @Test
    public void testNewPasswordAlwaysArgon2id() {
        assertTrue(LoginUtil.hashAndSalt(PASSWORD).startsWith(LoginUtil.ARGON2_DIGEST + ":"));
        assertTrue(LoginUtil.hashAndSalt(PASSWORD.toCharArray()).startsWith(LoginUtil.ARGON2_DIGEST + ":"));

        Account account = new Account();
        account.setPasswordSalted(PASSWORD.toCharArray());
        assertTrue(account.getPassword().startsWith(LoginUtil.ARGON2_DIGEST + ":"));
        assertFalse(LoginUtil.isLegacyHash(account.getPassword()));
        assertTrue(account.passwordMatches(PASSWORD.toCharArray()));
    }

    @Test
    public void testLegacyHashesStillVerifiable() {
        for (String digest : new String[]{LoginUtil.SHA256_HASH_DIGEST, LoginUtil.MD5_HASH_DIGEST}) {
            Account account = legacyAccount(digest);
            assertTrue(LoginUtil.isLegacyHash(account.getPassword()), digest);
            assertTrue(LoginUtil.needsRehash(account.getPassword()), digest);
            assertTrue(account.passwordMatches(PASSWORD.toCharArray()), digest);
            assertFalse(account.passwordMatches("wrong".toCharArray()), digest);
        }
    }

    @Test
    public void testIsLegacyHash() {
        assertTrue(LoginUtil.isLegacyHash("SHA-256:salt:hash"));
        assertTrue(LoginUtil.isLegacyHash("MD5:salt:hash"));
        assertTrue(LoginUtil.isLegacyHash("cleartext"));
        assertFalse(LoginUtil.isLegacyHash("ARGON2ID:salt:hash"));
        assertFalse(LoginUtil.isLegacyHash(null));
        assertFalse(LoginUtil.isLegacyHash(""));
        assertFalse(LoginUtil.isLegacyHash("SHIBBOLETH-TOKEN:abc"));
        assertFalse(LoginUtil.isLegacyHash("UNKNOWN:salt:hash"));
    }

    @Test
    public void testPasswordChangeRequiredClearedByNewPassword() {
        Account account = legacyAccount(LoginUtil.SHA256_HASH_DIGEST);
        account.put("other", "kept");
        assertFalse(account.isPasswordChangeRequired());

        account.setPasswordChangeRequired(true);
        assertTrue(account.isPasswordChangeRequired());
        assertEquals("kept", account.getJSONObject().optString("other"));

        account.setPasswordSalted(PASSWORD.toCharArray());
        assertFalse(account.isPasswordChangeRequired());
        assertFalse(account.getJSONObject().has(Account.JSON_KEY_PASSWORD_CHANGE_REQUIRED));
        assertEquals("kept", account.getJSONObject().optString("other"));
    }

    @Test
    public void testPasswordChangeRequiredLeavesEmptyJsonEmpty() {
        Account account = new Account();
        account.setPasswordChangeRequired(true);
        account.setPasswordChangeRequired(false);
        assertNull(account.getJSONData());
    }

    private static Account legacyAccount(String digest) {
        Account account = new Account();
        String salt = IdGenerator.makeId();
        account.setPasswordPlain(digest + ":" + salt + ":", LoginUtil.hash(digest, PASSWORD, salt));
        return account;
    }
}
