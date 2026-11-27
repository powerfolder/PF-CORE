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
package de.dal33t.powerfolder.util.net;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.text.ParseException;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * INT-1992: address ranges of the admin IP list and of net.trusted.proxies. 26.5: only the INT-1992 tests of the
 * NetworkUtilTest of develop.
 */
public class NetworkUtilTest {

    /** INT-1992: a range is an interval of addresses - octet by octet it missed addresses across a boundary */
    @Test
    public void testRangesAcrossOctetBoundaries() throws ParseException, UnknownHostException {
        String[][] table = {
            // range, address, contained
            {"10.0.5.0-10.1.0.0", "10.0.6.0", "true"},
            {"10.0.5.0-10.1.0.0", "10.0.255.255", "true"},
            {"10.0.5.0-10.1.0.0", "10.1.0.0", "true"},
            {"10.0.5.0-10.1.0.0", "10.1.0.1", "false"},
            {"10.0.5.0-10.1.0.0", "10.0.4.255", "false"},
            {"192.168.1.200-192.168.2.10", "192.168.1.250", "true"},
            {"192.168.1.200-192.168.2.10", "192.168.2.5", "true"},
            {"192.168.1.200-192.168.2.10", "192.168.2.11", "false"},
            {"192.168.1.200-192.168.2.10", "192.168.1.199", "false"},
            {"9.255.255.255-11.0.0.0", "10.200.3.4", "true"},
            {"9.255.255.255-11.0.0.0", "11.0.0.1", "false"},
            {"127.0.0.1", "127.0.0.1", "true"},
            {"127.0.0.1", "127.0.0.2", "false"},
        };
        for (String[] row : table) {
            assertEquals(row[0] + " contains " + row[1], Boolean.parseBoolean(row[2]),
                AddressRange.parseRange(row[0]).contains((Inet4Address) InetAddress.getByName(row[1])));
        }
    }

    /** INT-1992: CIDR networks, the syntax of net.trusted.proxies */
    @Test
    public void testCidrNetworks() throws ParseException, UnknownHostException {
        String[][] table = {
            {"10.0.0.0/8", "10.255.255.255", "true"},
            {"10.0.0.0/8", "11.0.0.0", "false"},
            {"192.168.4.0/22", "192.168.7.255", "true"},
            {"192.168.4.0/22", "192.168.8.0", "false"},
            {"192.168.5.77/22", "192.168.4.0", "true"},
            {"203.0.113.7/32", "203.0.113.7", "true"},
            {"203.0.113.7/32", "203.0.113.8", "false"},
            {"0.0.0.0/0", "255.255.255.255", "true"},
            {" 172.16.0.0 / 12 ", "172.31.0.1", "true"},
        };
        for (String[] row : table) {
            assertEquals(row[0] + " contains " + row[1], Boolean.parseBoolean(row[2]),
                AddressRange.parseRange(row[0]).contains((Inet4Address) InetAddress.getByName(row[1])));
        }
        assertEquals("192.168.4.0-192.168.7.255", AddressRange.parseRange("192.168.5.77/22").toString());
    }

    /** INT-1992: invalid entries are refused - and never handed to a name server */
    @Test
    public void testInvalidRanges() {
        for (String invalid : new String[]{"", "admin.example.com", "10.0.0.256", "300.1.1.1", "10.0.0.0/33",
            "10.0.0.9-10.0.0.1", "10.0.0", "10.0.0.1-", "2001:db8::1", "10.0.0.0/8/8", null})
        {
            try {
                AddressRange.parseRange(invalid);
                fail(String.valueOf(invalid));
            } catch (ParseException expected) {
                // refused
            }
        }
    }
}
