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
package de.dal33t.powerfolder.util;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.security.Token;

import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Utility class for login helpers
 * 
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc </a>
 * @version $Revision: 1.29 $
 */
public class LoginUtil {
    private LoginUtil() {
    }

    private static final int OBF_BYTE = 0xAA;
    public static final String MD5_HASH_DIGEST = "MD5";
    public static final String SHA256_HASH_DIGEST = "SHA-256";
    public static final String ARGON2_DIGEST = "ARGON2ID";

    /**
     * PFS-5539: Argon2id password hashing (RFC 9106). INT-2048: switched off by the server config
     * "security.password.argon2=false" to keep a downgrade possible: new passwords then salted SHA-256, clear text and
     * MD5 migrate to SHA-256.
     */
    private static volatile boolean argon2Enabled = true;

    public static void setArgon2Enabled(boolean enabled) {
        argon2Enabled = enabled;
    }

    public static boolean isArgon2Enabled() {
        return argon2Enabled;
    }

    private static final int ARGON2_ITERATIONS = 5;
    private static final int ARGON2_MEMORY_KB = 65536;
    private static final int ARGON2_PARALLELISM = 1;
    private static final int ARGON2_HASH_LENGTH = 32;
    private static final int ARGON2_SALT_LENGTH = 16;

    // PFS-5980: correct passwords remembered by matchesCached
    private static final int VERIFIED_PASSWORDS_MAX = 10_000;
    private static final SimpleCache<String, Boolean> VERIFIED_PASSWORDS = new SimpleCache<>(
        Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Pair<Date, Boolean>> eldest) {
                return size() > VERIFIED_PASSWORDS_MAX;
            }
        }), 10, TimeUnit.MINUTES);
    private static final byte[] VERIFIED_PASSWORD_PEPPER = new byte[16];
    /** Test hook: verifications run by matchesCached. */
    static final AtomicInteger VERIFICATIONS = new AtomicInteger();

    static {
        new SecureRandom().nextBytes(VERIFIED_PASSWORD_PEPPER);
    }
    /**
     * PFS-862: OTP validity
     */
    public static final long OTP_DEFAULT_VALIDITY_PERIOD = 1000L * 60;

    /**
     * Obfuscates a password into String. This does NOT mean the password is
     * Encrypted or secure, but it prevents accidentally reveal.
     * <p>
     * Passwords can easily deobfuscated by calling {@link #deobfuscate(String)}
     * 
     * @param password
     *            the password to obfuscate
     * @return the obfuscated password
     */
    public static String obfuscate(char[] password) {
        if (password == null) {
            return null;
        }
        CharBuffer cBuf = CharBuffer.wrap(password);
        byte[] buf = new byte[password.length * 3];
        ByteBuffer bBuf = ByteBuffer.wrap(buf);
        CharsetEncoder enc = Convert.UTF8.newEncoder();
        enc.encode(cBuf, bBuf, true);
        int len = bBuf.position();
        if (len != buf.length) {
            buf = Arrays.copyOf(buf, len);
        }
        for (int i = 0; i < buf.length; i++) {
            buf[i] = (byte) (buf[i] ^ OBF_BYTE);
            buf[i] = (byte) (buf[i] + 127);
        }
        return Base64.encodeBytes(buf, Base64.DONT_BREAK_LINES);
    }

    /**
     * Deobfuscates a obfuscated password by {@link #obfuscate(char[])}
     * 
     * @param passwordOBF
     *            the obfuscated password
     * @return the original password
     */
    public static char[] deobfuscate(String passwordOBF) {
        if (passwordOBF == null) {
            return null;
        }
        try {
            byte[] buf = Base64.decode(passwordOBF, Base64.DONT_BREAK_LINES);
            for (int i = 0; i < buf.length; i++) {
                buf[i] = (byte) (buf[i] - 127);
                buf[i] = (byte) (buf[i] ^ OBF_BYTE);
            }
            ByteBuffer bBuf = ByteBuffer.wrap(buf);
            char[] ca = new char[buf.length];
            CharBuffer cBuf = CharBuffer.wrap(ca);
            CharsetDecoder dec = Convert.UTF8.newDecoder();
            dec.decode(bBuf, cBuf, true);
            int len = cBuf.position();
            if (len != ca.length) {
                ca = Arrays.copyOf(ca, len);
            }
            return ca;
        } catch (IllegalArgumentException e) {
            Logger.getLogger(LoginUtil.class.getName()).log(
                Level.FINER,
                "Unable to decode obfuscated password: " + passwordOBF + ". "
                    + e, e);
            return null;
        } catch (Exception e) {
            Logger.getLogger(LoginUtil.class.getName()).log(
                Level.SEVERE,
                "Unable to decode obfuscated password: " + passwordOBF + ". "
                    + e, e);
            return null;
        }
    }

    /**
     * Decorates the login URL with credentials if given.
     * 
     * @param loginURL
     *            the login URL, e.g. http://localhost/login
     * @param username
     * @param password
     * @return the login URL with encoded credentials as parameters.
     */
    public static String decorateURL(String loginURL, String username,
        char[] password)
    {
        String url = loginURL;
        if (StringUtils.isNotBlank(username)) {
            url += "?";
            url += Constants.LOGIN_PARAM_USERNAME;
            url += "=";
            url += Util.encodeForURL(username);
            if (password != null && password.length > 0) {
                url += "&";
                url += Constants.LOGIN_PARAM_PASSWORD_OBF;
                url += "=";
                url += Util.encodeForURL(obfuscate(password));
            }
        }
        return url;
    }

    /**
     * Decorates the login URL with credentials if given.
     * 
     * @param loginURL
     *            the login URL, e.g. http://localhost/login
     * @param username
     * @param passwordObf
     *            the obfuscated password
     * @return the login URL with encoded credentials as parameters.
     */
    public static String decorateURL(String loginURL, String username,
        String passwordObf)
    {
        String url = loginURL;
        if (StringUtils.isNotBlank(username)) {
            url += "?";
            url += Constants.LOGIN_PARAM_USERNAME;
            url += "=";
            url += Util.encodeForURL(username);
        }
        if (StringUtils.isNotBlank(passwordObf)) {
            if (url.contains("?")) {
                url += "&";
            } else {
                url += "?";
            }
            url += Constants.LOGIN_PARAM_PASSWORD_OBF;
            url += "=";
            url += Util.encodeForURL(passwordObf);
        }
        return url;
    }

    public static boolean matches(char[] pwCandidate, String hashedPW) {
        if (StringUtils.isBlank(hashedPW)) {
            return false;
        }
        String[] parts = hashedPW.split(":");
        if (parts.length != 3) {
            // Legacy for clear text passwords
            return hashedPW != null && !hashedPW.startsWith(MD5_HASH_DIGEST)
                && !hashedPW.startsWith(SHA256_HASH_DIGEST)
                && Arrays.equals(pwCandidate, Util.toCharArray(hashedPW));
        }
        String digest = parts[0];
        if (ARGON2_DIGEST.equals(digest)) {
            return matchesArgon2(pwCandidate, parts[1], parts[2]);
        }
        if (digest.equalsIgnoreCase(MD5_HASH_DIGEST)
            || digest.equalsIgnoreCase(SHA256_HASH_DIGEST))
        {
            String salt = parts[1];
            String expectedHash = parts[2];
            String actualHash = hash(digest, Util.toString(pwCandidate), salt);
            return expectedHash.equals(actualHash);
        }
        return false;
    }

    /**
     * PFS-5980: {@link #matches(char[], String)} that remembers a correct password for a while, keyed by a peppered
     * digest of hash and candidate - never in clear, and a changed hash never matches an old entry. Wrong passwords
     * are never remembered.
     */
    public static boolean matchesCached(String pwCandidate, String hashedPW) {
        if (pwCandidate == null || StringUtils.isBlank(hashedPW)) {
            return matches(Util.toCharArray(pwCandidate), hashedPW);
        }
        String key = verifiedPasswordKey(pwCandidate, hashedPW);
        if (VERIFIED_PASSWORDS.getValidEntry(key) != null) {
            return true;
        }
        boolean correct = verify(pwCandidate, hashedPW);
        if (correct) {
            VERIFIED_PASSWORDS.put(key, Boolean.TRUE);
        }
        return correct;
    }

    private static boolean verify(String pwCandidate, String hashedPW) {
        VERIFICATIONS.incrementAndGet();
        return matches(pwCandidate.toCharArray(), hashedPW);
    }

    /** Test hook: forget all remembered passwords. */
    static void clearVerifiedPasswords() {
        VERIFIED_PASSWORDS.invalidateAll();
    }

    private static String verifiedPasswordKey(String pwCandidate, String hashedPW) {
        try {
            MessageDigest digest = MessageDigest.getInstance(SHA256_HASH_DIGEST);
            digest.update(VERIFIED_PASSWORD_PEPPER);
            digest.update(hashedPW.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(pwCandidate.getBytes(StandardCharsets.UTF_8));
            return java.util.Base64.getEncoder().encodeToString(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean matchesArgon2(char[] pwCandidate, String saltBase64, String expectedHashBase64) {
        try {
            byte[] salt = Base64.decode(saltBase64);
            byte[] expectedHash = Base64.decode(expectedHashBase64);

            Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                    .withSalt(salt)
                    .withIterations(ARGON2_ITERATIONS)
                    .withMemoryAsKB(ARGON2_MEMORY_KB)
                    .withParallelism(ARGON2_PARALLELISM)
                    .build();

            Argon2BytesGenerator generator = new Argon2BytesGenerator();
            generator.init(params);

            byte[] actualHash = new byte[expectedHash.length];
            generator.generateBytes(pwCandidate, actualHash);

            return MessageDigest.isEqual(expectedHash, actualHash);
        } catch (Exception e) {
            Logger.getLogger(LoginUtil.class.getName()).log(Level.WARNING,
                    "Argon2 verification failed: " + e.getMessage(), e);
            return false;
        }
    }

    /**
     * @return true if the password should be migrated to Argon2id: it is stored in any other form. While Argon2id is
     *         switched off: to salted SHA-256, only if it is clear text or MD5.
     */
    public static boolean needsRehash(String hashedPW) {
        if (argon2Enabled) {
            return hashedPW != null && !hashedPW.startsWith(ARGON2_DIGEST + ":");
        }
        return isLegacyHash(hashedPW) && !hashedPW.regionMatches(true, 0, SHA256_HASH_DIGEST + ":", 0,
            SHA256_HASH_DIGEST.length() + 1);
    }

    /**
     * INT-1829: @return true if the stored password is a legacy MD5 / SHA-256 hash (crackable offline) or clear text.
     *         Blank and Argon2id passwords are not legacy; neither are non-password markers like a Shibboleth token.
     */
    public static boolean isLegacyHash(String hashedPW) {
        if (StringUtils.isBlank(hashedPW) || hashedPW.startsWith(ARGON2_DIGEST + ":")) {
            return false;
        }
        String[] parts = hashedPW.split(":");
        if (parts.length == 3) {
            return parts[0].equalsIgnoreCase(MD5_HASH_DIGEST) || parts[0].equalsIgnoreCase(SHA256_HASH_DIGEST);
        }
        // Clear text, the same rule as matches()
        return !hashedPW.startsWith(MD5_HASH_DIGEST) && !hashedPW.startsWith(SHA256_HASH_DIGEST)
            && !hashedPW.contains(":");
    }

    public static boolean isHashed(String password) {
        if (password == null) {
            return false;
        }
        return password.startsWith(MD5_HASH_DIGEST + ":")
                || password.startsWith(SHA256_HASH_DIGEST + ":")
                || password.startsWith(ARGON2_DIGEST + ":");
    }

    public static String hashAndSalt(String password) {
        if (StringUtils.isBlank(password)) {
            return null;
        }
        return hashAndSalt(password.toCharArray());
    }

    /**
     * Hashes a password with Argon2id or, if switched off, salted SHA-256.
     * Format: "ARGON2ID:base64(salt):base64(hash)" or "SHA-256:salt:base64(hash)"
     */
    public static String hashAndSalt(char[] password) {
        if (password == null || password.length == 0) {
            return null;
        }
        if (argon2Enabled) {
            return hashArgon2(password);
        }
        return hashAndSaltLegacy(new String(password));
    }

    private static String hashArgon2(char[] password) {
        byte[] salt = new byte[ARGON2_SALT_LENGTH];
        new SecureRandom().nextBytes(salt);

        Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withSalt(salt)
                .withIterations(ARGON2_ITERATIONS)
                .withMemoryAsKB(ARGON2_MEMORY_KB)
                .withParallelism(ARGON2_PARALLELISM)
                .build();

        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(params);

        byte[] hash = new byte[ARGON2_HASH_LENGTH];
        generator.generateBytes(password, hash);

        return ARGON2_DIGEST + ':' + Base64.encodeBytes(salt) + ':' + Base64.encodeBytes(hash);
    }

    private static String hashAndSaltLegacy(String password) {
        String salt = IdGenerator.makeId();
        return SHA256_HASH_DIGEST + ':' + salt + ':' + hash(SHA256_HASH_DIGEST, password, salt);
    }

    /**
     * Legacy digest (1597 plain rounds): verifies stored MD5 / SHA-256 hashes, stores new SHA-256 ones only while
     * Argon2id is switched off.
     *
     * @param password
     *            the password to process
     * @return the hashed password and salt.
     */
    public static String hash(String digest, String password, String salt) {
        String input = password + salt;
        byte[] in = input.getBytes(Convert.UTF8);
        for (int i = 0; i < 1597; i++) {
            in = digest(digest, in);
        }
        return Base64.encodeBytes(in);
    }

    /**
     * Clears a password array to avoid keeping the password in plain text in
     * memory.
     * 
     * @param password
     *            the password array to clear. Array is destroyed and unusable
     *            after.
     */
    public static void clear(char[] password) {
        if (password == null || password.length == 0) {
            return;
        }
        for (int i = 0; i < password.length; i++) {
            password[i] = (char) 0;
        }
    }

    public static String generateOTP() {
        return generateOTP(OTP_DEFAULT_VALIDITY_PERIOD);
    }

    public static String generateOTP(long validMS) {
        return Token.generate(new Date(System.currentTimeMillis() + validMS));
    }

    public static boolean isOTPValid(String otp) {
        return !Token.isExpired(otp);
    }

    /**
     * PFS-569: Hack alert!
     * 
     * @param controller
     * @return
     */
    public static String getInviteUsernameLabel(Controller controller) {
        if (isUsernameShibboleth(controller)) {
            return Translation.get("general.email") + ':';
        }
        return getUsernameLabel(controller);
    }

    /**
     * #2401: Texts: "Email" should not be shown if using AD username, e.g. on
     * login
     * 
     * @param controller
     * @return
     */
    public static String getUsernameLabel(Controller controller) {
        return getUsernameText(controller) + ':';
    }

    /**
     * #2401: Texts: "Email" should not be shown if using AD username, e.g. on
     * login
     * 
     * @param controller
     * @return
     */
    public static String getUsernameText(Controller controller) {
        Reject.ifNull(controller, "Controller");
        if (isUsernameEmailOnly(controller)) {
            return Translation.get("general.email");
        } else if (isUsernameAny(controller)) {
            return Translation.get("general.username") + '/'
                + Translation.get("general.email");
        } else {
            if (isBoolConfValue(controller)) {
                return Translation.get("general.username");
            }
            // Otherwise return text of config entry.
            return ConfigurationEntry.SERVER_USERNAME_IS_EMAIL
                .getValue(controller);
        }
    }

    public static boolean isValidUsername(Controller controller, String username)
    {
        if (StringUtils.isBlank(username)) {
            return false;
        }
        if (isUsernameAny(controller)) {
            return true;
        }
        if (ConfigurationEntry.SERVER_USERNAME_IS_EMAIL
            .getValueBoolean(controller))
        {
            return Util.isValidEmail(username);
        }
        return true;
    }

    private static boolean isUsernameShibboleth(Controller controller) {
        String v = ConfigurationEntry.SERVER_USERNAME_IS_EMAIL
            .getValue(controller);
        if (v == null) {
            return false;
        }
        return v.toLowerCase().contains("shibboleth")
            || v.toLowerCase().contains("bwidm")
            || v.toLowerCase().contains("nutzerkennung");
    }

    public static boolean isUsernameEmailOnly(Controller controller) {
        if (isUsernameAny(controller)) {
            return false;
        }
        if (!isBoolConfValue(controller)) {
            return false;
        }
        return ConfigurationEntry.SERVER_USERNAME_IS_EMAIL
            .getValueBoolean(controller);
    }

    public static boolean isUsernameAny(Controller controller) {
        String v = ConfigurationEntry.SERVER_USERNAME_IS_EMAIL
            .getValue(controller);
        return "both".equalsIgnoreCase(v);
    }

    public static boolean isBoolConfValue(Controller controller) {
        String value = ConfigurationEntry.SERVER_USERNAME_IS_EMAIL
            .getValue(controller);
        if (value == null) {
            return false;
        }
        return value.equalsIgnoreCase("true")
            || value.equalsIgnoreCase("false");
    }

    /**
     * Calculates the SHA digest and returns the value as a 16 element
     * {@code byte[]}.
     * 
     * @param data
     *            Data to digest
     * @return digest
     */
    private static byte[] digest(String digest, byte[] data) {
        return getDigest(digest).digest(data);
    }

    /**
     * Returns a MessageDigest for the given {@code algorithm}.
     * 
     * @param algorithm
     *            The MessageDigest algorithm name.
     * @return An MD5 digest instance.
     * @throws RuntimeException
     *             when a {@link NoSuchAlgorithmException} is caught,
     */
    private static MessageDigest getDigest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e.getMessage());
        }
    }

    /**
     * PFS-1643: Password policy (unix). 1 digit, 1 lower case, 1 upper case, 1
     * special char, at least 8 character.
     * <p>
     * Needs to match pattern in password-rules.js
     * 
     * @param password
     * @return
     */
    public static boolean satisfiesUnixPolicy(String password) {
        if (password == null) {
            return false;
        }
        // /^(?=\S*?[A-Z])(?=\S*?[a-z])(?=\S*?[0-9])(?=\S*?[^\w\*])\S{8,}$/
        String pattern = "(?=.*[0-9])(?=.*[a-z])(?=.*[A-Z])(?=\\S*?[^a-zA-Z0-9])(?=\\S+$).{8,}";

        // Explanations
        // (?=.*[0-9]) a digit must occur at least once
        // (?=.*[a-z]) a lower case letter must occur at least once
        // (?=.*[A-Z]) an upper case letter must occur at least once
        // (?=\S*?[^a-zA-Z0-9]) a special character must occur at least once (more) (every non-whitespace character except a-z or A-Z or 0-9)
        // (?=.*[@#$%^&+=]) a special character must occur at least once
        // (?=\\S+$) no whitespace allowed in the entire string
        // .{8,} at least 8 characters

        return password.matches(pattern);
    }
}
