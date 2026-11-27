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
import de.dal33t.powerfolder.util.test.TestHelper;
import junit.framework.TestCase;

public class TokenTest extends TestCase {

    public void testGenerateToken() {
        Token token = Token.newAccessToken(150000L, testAccount());
        assertFalse(token.hasSecret());
        assertFalse(token.isValid());
        assertFalse(token.isExpired());
        assertFalse(token.isRevoked());

        String secret = token.generateSecret();
        String id = Token.extractId(secret);

        assertNotNull(id);
        assertEquals(token.getId(), id);
        assertFalse(Token.isExpired(secret));
        assertNotNull(secret);
        assertTrue(token.hasSecret());
        assertTrue(token.isValid());
        assertFalse(token.isExpired());
        assertFalse(token.isRevoked());
        assertTrue(token.matches(secret));
        assertTrue(token.validate(secret));
    }

    public void testExpireToken() {
        // 500 ms validity could pass before the first isValid() on a loaded CI runner: generous validity, then
        // wait for the expiry with a condition instead of a fixed sleep.
        Token token = Token.newAccessToken(5000L, testAccount());
        String secret = token.generateSecret();

        assertTrue(token.isValid());
        assertFalse(token.isExpired());

        TestHelper.waitForCondition(30, token::isExpired);

        assertFalse(token.isValid());
        assertTrue(token.isExpired());
        assertTrue(Token.isExpired(secret));
        assertFalse(token.validate(secret));
    }

    public void testRevokeToken() {
        Token token = Token.newAccessToken(150000L, testAccount());
        String secret = token.generateSecret();

        assertTrue(token.isValid());
        assertFalse(token.isRevoked());

        token.revoke();

        assertFalse(token.isValid());
        assertTrue(token.isRevoked());
        assertFalse(token.validate(secret));
    }

    public void testInvalidTokens() {
        Token token = Token.newAccessToken(150000L, testAccount());
        String secret = token.generateSecret();
        assertTrue(token.isValid());
        assertTrue(token.validate(secret));

        assertFalse(token.validate(null));
        assertFalse(token.validate(""));
        assertFalse(token.validate("  "));
        assertFalse(token.validate("dsflfl//754358xx.."));

        assertNull(Token.extractId(null));
        assertNull(Token.extractId(""));
        assertNull(Token.extractId("  "));
        assertNull(Token.extractId("xx..f.df.d45458d9fg8d89f789dsfdsju//"));

        Token anotherToken = Token.newAccessToken(150000L, testAccount());
        String anotherSecret = anotherToken.generateSecret();
        assertFalse(token.validate(anotherSecret));

        try {
            assertNull(token.generateSecret());
            fail("Token must not generated another secret");
        } catch (Exception e) {
        }

        try {
            Token.newAccessToken(-150000L, testAccount());
            fail("Expired token must not be generated");
        } catch (Exception e) {
        }
    }

    public void testLooksLikeToken() {
        Token token = Token.newAccessToken(150000L, testAccount());
        String secret = token.generateSecret();

        assertTrue(Token.looksLikeToken(secret.toCharArray()));

        assertFalse(Token.looksLikeToken(null));
        assertFalse(Token.looksLikeToken(new char[0]));
        assertFalse(Token.looksLikeToken("short".toCharArray()));
        assertFalse(Token.looksLikeToken("mypassword123".toCharArray()));
        assertFalse(Token.looksLikeToken("P@ssw0rd!#$%".toCharArray()));

        // Hyphen in password — false positive is acceptable, isExpired will filter it out
        assertTrue(Token.looksLikeToken("my-password-123".toCharArray()));
    }

    /** INT-1987: a merge or add-email link proves access to a mailbox only - its secret never logs in. */
    public void testVerificationTokensNeverLogIn() {
        for (Token token : new Token[]{Token.newMergeToken("initiator"), Token.newAddEmailToken("initiator")}) {
            assertNull("No accountInfo - no login with the secret", token.getAccountInfo());
            assertEquals("initiator", token.getVerificationAccountOID());
            assertFalse("No password reset with the secret", token.isPasswordReset());
            String secret = token.generateSecret();
            assertTrue(token.validate(secret));
            assertFalse("The token ID is no secret", token.validate(token.getId()));
        }
        assertNull(Token.newPasswordResetToken("initiator").getVerificationAccountOID());
        assertNull(Token.newAccessToken(150000L, testAccount()).getVerificationAccountOID());
        try {
            Token.newMergeToken(" ");
            fail("Blank account OID");
        } catch (RuntimeException expected) {
            // refused
        }
    }

    private static AccountInfo testAccount() {
        return new Account().createInfo();
    }
}
