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
 */
package de.dal33t.powerfolder.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * INT-1851: A compressed message ends with its deflate data - bytes behind it (no GZIP trailer is written, the receive
 * buffer may hold an older message) are never read as a trailer.
 */
public class ByteSerializerCompressedTest {

    private static final String MESSAGE = "Filelist " + "x".repeat(2000);

    @ParameterizedTest
    @ValueSource(ints = {0, 3, 8, 64})
    public void staleBytesBehindTheMessageAreIgnored(int stale) throws Exception {
        byte[] message = ByteSerializer.serializeStatic(MESSAGE, true);
        byte[] buffer = Arrays.copyOf(message, message.length + stale);
        Arrays.fill(buffer, message.length, buffer.length, (byte) 0x5a);

        assertEquals(MESSAGE, ByteSerializer.deserializeStatic(buffer, true));
    }

    /**
     * The old stream read the trailer whenever the last code of the deflate data arrived in a later input chunk (512
     * bytes) than the last inflated byte - for some message sizes only.
     */
    @ParameterizedTest
    @ValueSource(ints = {3, 8, 64})
    public void staleBytesBehindAMessageOfAnySizeAreIgnored(int stale) throws Exception {
        Random random = new Random(1851);
        for (int length = 1000; length < 3000; length++) {
            StringBuilder text = new StringBuilder(length);
            for (int i = 0; i < length; i++) {
                text.append((char) ('a' + random.nextInt(26)));
            }
            byte[] message = ByteSerializer.serializeStatic(text.toString(), true);
            byte[] buffer = Arrays.copyOf(message, message.length + stale);
            Arrays.fill(buffer, message.length, buffer.length, (byte) 0x5a);

            assertEquals(text.toString(), ByteSerializer.deserializeStatic(buffer, true), "length " + length);
        }
    }

    @Test
    public void aMessageWithAGzipTrailerStillReads() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(new GZIPOutputStream(bytes))) {
            out.writeUnshared(MESSAGE);
        }

        assertEquals(MESSAGE, ByteSerializer.deserializeStatic(bytes.toByteArray(), true));
    }

    @Test
    public void aHeaderWithOptionalFieldsIsSkipped() throws Exception {
        byte[] message = ByteSerializer.serializeStatic(MESSAGE, true);

        assertEquals(MESSAGE, ByteSerializer.deserializeStatic(withOptionalHeaderFields(message, false), true));
    }

    @Test
    public void aHeaderCutInsideTheNameIsRefused() throws Exception {
        byte[] header = Arrays.copyOf(withOptionalHeaderFields(new byte[10], true), 20);

        assertThrows(IOException.class, () -> ByteSerializer.deserializeStatic(header, true));
    }

    /**
     * @return the 10-byte GZIP header of {@code message} with FEXTRA, FNAME, FCOMMENT and FHCRC set and filled, then
     * the deflate data of {@code message}
     */
    private static byte[] withOptionalHeaderFields(byte[] message, boolean unterminatedName) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{0x1f, (byte) 0x8b, 8, 4 | 8 | 16 | 2, 0, 0, 0, 0, 0, 0});
        out.write(new byte[]{3, 0, 'a', 'b', 'c'});
        out.write("file.bin".getBytes(StandardCharsets.US_ASCII));
        if (unterminatedName) {
            return out.toByteArray();
        }
        out.write(0);
        out.write("comment".getBytes(StandardCharsets.US_ASCII));
        out.write(0);
        out.write(new byte[]{0x12, 0x34});
        out.write(message, 10, message.length - 10);
        return out.toByteArray();
    }

    @Test
    public void aCorruptMessageIsRefused() throws Exception {
        byte[] message = ByteSerializer.serializeStatic(MESSAGE, true);
        for (int i = 12; i < message.length; i++) {
            message[i] = (byte) 0xff;
        }

        assertThrows(IOException.class, () -> ByteSerializer.deserializeStatic(message, true));
    }

    @Test
    public void aCutMessageIsRefused() throws Exception {
        byte[] message = ByteSerializer.serializeStatic(MESSAGE, true);

        assertThrows(IOException.class,
            () -> ByteSerializer.deserializeStatic(Arrays.copyOf(message, message.length / 2), true));
    }
}
