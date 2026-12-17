/*
 * Copyright 2004 - 2015 Christian Sprajc. All rights reserved.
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
 * $Id: Constants.java 11478 2010-02-01 15:25:42Z tot $
 */
package de.dal33t.powerfolder.security;


import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import de.dal33t.powerfolder.light.AccountInfo;
import de.dal33t.powerfolder.util.LoginUtil;
import de.dal33t.powerfolder.util.test.TestHelper;

import java.util.Date;
public class TokenTest {

    @Test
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

    @Test
    public void testExpireToken() {
        // PFS-5561: 500ms validity was too tight - on a loaded CI runner more
        // than 500ms could pass between creation and the isValid() check, so
        // the token was already expired. Use a comfortable validity and wait
        // for the expiry with a condition instead of a fixed sleep.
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

    @Test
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

    @Test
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

    /** INT-1987: a merge or add-email link proves access to a mailbox only - its secret never logs in. */
    @Test
    public void verificationTokensNeverLogIn() {
        for (Token token : new Token[]{Token.newMergeToken("initiator"), Token.newAddEmailToken("initiator")}) {
            assertNull(token.getAccountInfo(), "No accountInfo - no login with the secret");
            assertEquals("initiator", token.getVerificationAccountOID());
            assertFalse(token.isPasswordReset(), "No password reset with the secret");
            String secret = token.generateSecret();
            assertTrue(token.validate(secret));
            assertFalse(token.validate(token.getId()), "The token ID is no secret");
        }
        assertNull(Token.newPasswordResetToken("initiator").getVerificationAccountOID());
        assertNull(Token.newAccessToken(150000L, testAccount()).getVerificationAccountOID());
        assertThrows(RuntimeException.class, () -> Token.newMergeToken(" "));
    }

    @Test
    public void testMCPAccessToken() {
        Token token = Token.newMCPAccessToken(150000L, testAccount(), "client-abc");
        String secret = token.generateSecret();

        assertTrue(token.isMCP());
        assertEquals("client-abc", token.getMCPClientId());
        assertFalse(token.isMCPRefreshToken());
        assertTrue(token.validate(secret));
    }

    @Test
    public void testMCPRefreshToken() {
        Token token = Token.newMCPRefreshToken(150000L, testAccount(), "client-abc");

        assertTrue(token.isMCP());
        assertEquals("client-abc", token.getMCPClientId());
        assertTrue(token.isMCPRefreshToken());
    }

    /** INT-2077: the given end is kept to the millisecond, in the token and in its secret */
    @Test
    public void testMCPRefreshTokenWithFixedEnd() {
        Date end = new Date(System.currentTimeMillis() + 150000L);

        Token token = Token.newMCPRefreshToken(end, testAccount(), "client-abc");

        assertTrue(token.isMCPRefreshToken());
        assertEquals("client-abc", token.getMCPClientId());
        assertEquals(end, token.getValidTo());
        assertEquals(end.getTime(), Token.getValidTo(token.generateSecret()));
    }

    @Test
    public void testNonMCPTokensAreNotMCP() {
        Token plain = Token.newAccessToken(150000L, testAccount());
        assertFalse(plain.isMCP());
        assertNull(plain.getMCPClientId());

        Token webdav = Token.newAccessToken(150000L, testAccount());
        webdav.setWebDAV();
        assertTrue(webdav.isWebDAV());
        assertFalse(webdav.isMCP());
        assertNull(webdav.getMCPClientId());

        Token oauth = Token.newOAuthAccessToken(testAccount());
        assertFalse(oauth.isMCP());
        assertNull(oauth.getMCPClientId());
    }

    @Test
    public void testMCPClientIdParsing() {
        Token token = Token.newMCPAccessToken(150000L, testAccount(), "client-abc");

        token.addNotesWithDate("revoked by admin");
        assertTrue(token.isMCP());
        assertEquals("client-abc", token.getMCPClientId());

        token.setNotes("access_token");
        assertFalse(token.isMCP());
        assertNull(token.getMCPClientId());

        token.setNotes(Token.NOTES_MCP_PREFIX);
        assertFalse(token.isMCP());
        assertNull(token.getMCPClientId());

        token.setNotes(Token.NOTES_MCP_PREFIX + "   ");
        assertFalse(token.isMCP());

        token.setNotes("mcp-not-a-marker");
        assertFalse(token.isMCP());

        try {
            Token.newMCPAccessToken(150000L, testAccount(), null);
            fail("MCP token without client id must not be generated");
        } catch (Exception e) {
        }
    }

    @Test
    public void testMCPTokenKindMarkersUnchanged() {
        assertEquals("access_token", Token.NOTES_ACCESS_TOKEN);
        assertEquals("refresh_token", Token.NOTES_REFRESH_TOKEN);
    }

    @Test
    public void testMCPRefreshTokenWithCRLFNotes() {
        Token token = Token.newMCPRefreshToken(150000L, testAccount(), "client-abc");
        token.setNotes(Token.NOTES_REFRESH_TOKEN + "\r\n" + Token.NOTES_MCP_PREFIX + "client-abc");

        assertTrue(token.isMCP());
        assertTrue(token.isMCPRefreshToken());
        assertEquals("client-abc", token.getMCPClientId());
    }

    @Test
    public void testMCPAccessTokenWithRefreshTokenInLaterNotesLine() {
        Token token = Token.newMCPAccessToken(150000L, testAccount(), "client-abc");
        token.addNotesWithDate("rotated from refresh_token");

        assertTrue(token.getNotes().contains(Token.NOTES_REFRESH_TOKEN));
        assertTrue(token.isMCP());
        assertFalse(token.isMCPRefreshToken());

        token.setNotes(Token.NOTES_ACCESS_TOKEN + "\r\n" + Token.NOTES_MCP_PREFIX + "client-abc\r\n"
            + Token.NOTES_REFRESH_TOKEN);
        assertTrue(token.isMCP());
        assertFalse(token.isMCPRefreshToken());
    }

    @Test
    public void testMCPClientIdWithCRLFNotes() {
        Token token = Token.newMCPAccessToken(150000L, testAccount(), "client-abc");
        token.setNotes("access_token\r\nmcp:x");

        assertEquals("x", token.getMCPClientId());
        assertTrue(token.isMCP());
        assertFalse(token.isMCPRefreshToken());
    }

    @Test
    public void testPlainOAuthRefreshTokenIsNotMCPRefreshToken() {
        Token token = Token.newOAuthRefreshToken(testAccount());

        assertFalse(token.isMCP());
        assertFalse(token.isMCPRefreshToken());
    }

    @Test
    public void testSecretHelpers() {
        Date validTo = new Date(System.currentTimeMillis() + 150000L);
        String secret = Token.newSecret("id-1", validTo);
        String hash = LoginUtil.hashAndSalt(secret);

        assertEquals("id-1", Token.extractId(secret));
        assertEquals(validTo.getTime(), Token.getValidTo(secret));
        assertNotEquals(secret, hash);
        assertTrue(Token.matchesSecret("id-1", hash, secret));

        assertFalse(Token.matchesSecret("id-1", hash, null));
        assertFalse(Token.matchesSecret("id-1", hash, ""));
        assertFalse(Token.matchesSecret("id-1", hash, "   "));
        assertFalse(Token.matchesSecret("id-1", hash, Token.newSecret("id-1", validTo)));
        assertFalse(Token.matchesSecret("id-2", hash, secret));
        assertFalse(Token.matchesSecret("id-1", null, secret));
        assertFalse(Token.matchesSecret("id-1", "", secret));
    }

    @Test
    public void testSecretFormatAndHashingUnchanged() {
        Token token = Token.newAccessToken(150000L, testAccount());
        String secret = token.generateSecret();

        // Format: <id>-<Base58 of validTo + random>, stored as LoginUtil salted hash.
        assertTrue(secret.startsWith(token.getId() + "-"));
        assertEquals(token.getValidTo().getTime(), Token.getValidTo(secret));
        assertTrue(LoginUtil.matches(secret.toCharArray(), token.getSecret()));

        // A secret built and hashed the pre-PFC-3577 way still validates.
        Token legacy = Token.newAccessToken(150000L, testAccount());
        String legacySecret = legacy.getId() + "-" + Token.generate(legacy.getValidTo());
        String legacyHash = LoginUtil.hashAndSalt(legacySecret);
        assertTrue(Token.matchesSecret(legacy.getId(), legacyHash, legacySecret));
    }

    private static AccountInfo testAccount() {
        return new Account().createInfo();
    }
}
