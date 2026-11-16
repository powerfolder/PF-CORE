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
package de.dal33t.powerfolder.util.delta;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import de.dal33t.powerfolder.util.Reject;
import de.dal33t.powerfolder.util.RingBuffer;

/**
 * Creates arrays of PartInfos given the algorithms to use and a data set.
 *
 * @author Dennis "Dante" Waldherr
 * @version $Revision: 4280 $
 */
public class PartInfoMatcher implements Closeable {
    private static final int BUFFER_SIZE = 16384;
    /**
     * PFC-3660: Bits of the checksum filter. Most rolling checksums of a non-matching region miss it, so the map
     * lookup (with boxing) is only done for likely candidates.
     */
    private static final int FILTER_BITS = 20;
    private static final int FILTER_MASK = (1 << FILTER_BITS) - 1;
    /**
     * PFC-3660: Bytes between two checks whether the matching is still wanted.
     */
    private static final int CANCEL_CHECK_INTERVAL = 1 << 16;

    private final RollingChecksum chksum;
    private final MessageDigest digester;
    private final RingBuffer rbuf;
    private final byte[] buf = new byte[BUFFER_SIZE];
    private final Map<Long, List<PartInfo>> partCache = new HashMap<>();
    private final long[] checksumFilter = new long[(1 << FILTER_BITS) / 64];
    private final byte[] dbuf;
    private final InputStream in;
    private final BooleanSupplier cancelled;

    /**
     * PFC-3660: Read-ahead for the byte-by-byte scan, so it does not go through the (synchronized) stream per byte.
     * Every read of the stream goes through it ({@link #readData}, {@link #nextByte}).
     */
    private final byte[] ahead = new byte[BUFFER_SIZE];
    private int aheadPos;
    private int aheadLen;

    private long pos;

    public PartInfoMatcher(InputStream in, RollingChecksum chksum, MessageDigest digester, PartInfo[] partInfos) {
        this(in, chksum, digester, partInfos, null);
    }

    /**
     * @param cancelled
     *            checked regularly; when it returns true, {@link #nextMatch()} stops with an
     *            {@link InterruptedException}. May be null.
     */
    public PartInfoMatcher(InputStream in, RollingChecksum chksum, MessageDigest digester, PartInfo[] partInfos,
        BooleanSupplier cancelled)
    {
        Reject.noNullElements(in, chksum, digester, partInfos);
        this.in = in;
        this.chksum = chksum;
        this.digester = digester;
        this.cancelled = cancelled != null ? cancelled : () -> false;

        rbuf = new RingBuffer(chksum.getFrameSize());
        dbuf = new byte[chksum.getFrameSize()];
        for (PartInfo info : partInfos) {
            partCache.computeIfAbsent(info.getChecksum(), k -> new LinkedList<>()).add(info);
            int bit = filterBit(info.getChecksum());
            checksumFilter[bit >>> 6] |= 1L << bit;
        }
    }

    private static int filterBit(long checksum) {
        return (int) (checksum ^ (checksum >>> FILTER_BITS)) & FILTER_MASK;
    }

    private boolean mayMatch(long checksum) {
        int bit = filterBit(checksum);
        return (checksumFilter[bit >>> 6] & (1L << bit)) != 0;
    }

    private void checkCancelled() throws InterruptedException {
        if (Thread.interrupted() || cancelled.getAsBoolean()) {
            throw new InterruptedException();
        }
    }

    /**
     * Reads from the read-ahead first, then from the stream.
     */
    private int readData(byte[] b, int off, int len) throws IOException {
        if (aheadPos < aheadLen) {
            int n = Math.min(len, aheadLen - aheadPos);
            System.arraycopy(ahead, aheadPos, b, off, n);
            aheadPos += n;
            return n;
        }
        return in.read(b, off, len);
    }

    /**
     * @return the next byte or -1 at the end of the stream
     */
    private int nextByte() throws IOException {
        if (aheadPos >= aheadLen) {
            int read = in.read(ahead, 0, ahead.length);
            if (read <= 0) {
                return -1;
            }
            aheadPos = 0;
            aheadLen = read;
        }
        return ahead[aheadPos++] & 0xff;
    }

    @Override
    public void close() throws IOException {
        in.close();
    }

    public MatchInfo nextMatch() throws IOException, InterruptedException {
        checkCancelled();
        // Step 1: Fill buffer for matching
        int rem = rbuf.remaining();

        while (rem > 0) {
            int amount = Math.min(rem, BUFFER_SIZE);
            int read = readData(buf, 0, amount);
            if (read == -1) {
                break;
            }
            pos += read;
            rem -= read;
            chksum.update(buf, 0, read);
            rbuf.write(buf, 0, read);
        }
        // Step 2: If the buffer is full, try to find a match or EOF
        int untilCheck = CANCEL_CHECK_INTERVAL;
        while (rbuf.remaining() == 0) {
            if (--untilCheck == 0) {
                checkCancelled();
                untilCheck = CANCEL_CHECK_INTERVAL;
            }
            long value = chksum.getValue();
            List<PartInfo> lookup = mayMatch(value) ? partCache.get(value) : null;
            if (lookup != null) {
                rbuf.peek(dbuf, 0, chksum.getFrameSize());
                byte[] digest = digester.digest(dbuf);

                for (PartInfo info : lookup) {
                    if (Arrays.equals(digest, info.getDigest())) {
                        MatchInfo retval = new MatchInfo(info, pos - chksum.getFrameSize());
                        rbuf.reset();
                        return retval;
                    }
                }
            }
            rbuf.skip(1);
            int data = nextByte();
            if (data == -1) {
                break;
            }
            pos++;
            rbuf.write(data);
            chksum.update(data);
        }
        // Step 3: If we got on EOF before try to finalize the result or return null if all is done
        rem = (int) (pos % chksum.getFrameSize());
        if (rem > 0) {
            pos -= rem;

            int av = rbuf.available();
            rbuf.peek(dbuf, 0, av);
            digester.update(dbuf, 0, av);

            rem = chksum.getFrameSize() - rem;

            for (int i = 0; i < rem; i++) {
                chksum.update(0);
                digester.update((byte) 0);
            }

            byte[] digest = digester.digest();
            List<PartInfo> mList = partCache.get(chksum.getValue());

            if (mList != null) {
                for (PartInfo info : mList) {
                    if (Arrays.equals(digest, info.getDigest())) {
                        return new MatchInfo(info, pos);
                    }
                }
            }
        }
        return null;
    }
}
