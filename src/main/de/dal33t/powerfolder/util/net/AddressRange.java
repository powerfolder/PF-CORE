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

import de.dal33t.powerfolder.util.logging.LoggingManager;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.text.ParseException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * This class represents an IP range in a subnet.
 * Instances are immutable.
 *
 * @author Dennis "Dante" Waldherr
 * @version $Revision$
 */
public final class AddressRange {
	private static final String IPV4 = "(\\d{1,3}(?:\\.\\d{1,3}){3})";
	private static final Pattern addressPattern = Pattern
		.compile("\\s*" + IPV4 + "\\s*(?:-\\s*" + IPV4 + ")?\\s*");
	/** INT-1992: a network in CIDR notation, e.g. 10.0.0.0/8 - the syntax of net.trusted.proxies */
	private static final Pattern cidrPattern = Pattern.compile("\\s*" + IPV4 + "\\s*/\\s*(\\d{1,2})\\s*");
	private static final long MASK_32 = 0xFFFFFFFFL;

	private Inet4Address start;
	private Inet4Address end;

	public AddressRange(Inet4Address start, Inet4Address end) {
		super();
		this.start = start;
		this.end = end;
	}

	/**
	 * Parses a single IPv4 address, a range {@code a.b.c.d-e.f.g.h} or a network {@code a.b.c.d/n}. INT-1992: the
	 * octets are parsed here, never handed to a name server.
	 */
	public static AddressRange parseRange(String s) throws ParseException {
		if (s == null) {
			throw new ParseException("null", 0);
		}
		Matcher cidr = cidrPattern.matcher(s);
		if (cidr.matches()) {
			int prefix = Integer.parseInt(cidr.group(2));
			if (prefix > 32) {
				throw new ParseException(s, 0);
			}
			long mask = prefix == 0 ? 0 : MASK_32 << (32 - prefix) & MASK_32;
			long network = toLong(parseAddress(cidr.group(1), s)) & mask;
			return new AddressRange(toAddress(network), toAddress(network | ~mask & MASK_32));
		}
		Matcher m = addressPattern.matcher(s);
		if (!m.matches()) {
			throw new ParseException(s, 0);
		}
		Inet4Address first = parseAddress(m.group(1), s);
		Inet4Address last = m.group(2) != null ? parseAddress(m.group(2), s) : first;
		if (toLong(first) > toLong(last)) {
			throw new ParseException(s, 0);
		}
		return new AddressRange(first, last);
	}

	private static Inet4Address parseAddress(String address, String s) throws ParseException {
		String[] octets = address.split("\\.");
		byte[] bytes = new byte[4];
		for (int i = 0; i < bytes.length; i++) {
			int octet = Integer.parseInt(octets[i]);
			if (octet > 255) {
				throw new ParseException(s, 0);
			}
			bytes[i] = (byte) octet;
		}
		return toAddress(bytes);
	}

	private static Inet4Address toAddress(long value) {
		return toAddress(new byte[]{(byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value});
	}

	private static Inet4Address toAddress(byte[] bytes) {
		try {
			return (Inet4Address) InetAddress.getByAddress(bytes);
		} catch (UnknownHostException e) {
			// Four bytes are always an IPv4 address
			throw new IllegalStateException(e);
		}
	}

	/** INT-1992: the address as unsigned 32-bit number - a range is an interval of these, across octet boundaries */
	private static long toLong(Inet4Address address) {
		byte[] b = address.getAddress();
		return (b[0] & 0xFFL) << 24 | (b[1] & 0xFFL) << 16 | (b[2] & 0xFFL) << 8 | b[3] & 0xFFL;
	}

	public Inet4Address getEnd() {
		return end;
	}

	/**
	 * @param addr A inet address, only IPv4 supported at the moment
	 * @return if matches in the address range
	 */
	public boolean contains(InetAddress addr) {
		if (addr instanceof Inet4Address) {
			return contains((Inet4Address) addr);
		}
		return false;
	}

	/**
	 * Checks if the given address is in range of the interval [start, end].
	 * @param addr the address to check
	 * @return true if the address is contained in this range
	 */
	public boolean contains(Inet4Address addr) {
		if (addr == null) {
			return false;
		}
		// INT-1992: compared as numbers - octet by octet a range like 10.0.5.0-10.1.0.0 missed 10.0.6.0
		long a = toLong(addr);
		return a >= toLong(start) && a <= toLong(end);
	}

	@Override
	public int hashCode() {
		final int PRIME = 31;
		int result = 1;
		result = PRIME * result + ((end == null) ? 0 : end.hashCode());
		result = PRIME * result + ((start == null) ? 0 : start.hashCode());
		return result;
	}

	@Override
	public boolean equals(Object obj) {
		if (this == obj)
			return true;
		if (obj == null)
			return false;
		if (getClass() != obj.getClass())
			return false;
		final AddressRange other = (AddressRange) obj;
		if (end == null) {
			if (other.end != null)
				return false;
		} else if (!end.equals(other.end))
			return false;
		if (start == null) {
			if (other.start != null)
				return false;
		} else if (!start.equals(other.start))
			return false;
		return true;
	}

	public Inet4Address getStart() {
		return start;
	}

	@Override
	public String toString() {
		StringBuilder b = new StringBuilder();
		String t = start.toString();
		b.append(t.substring(t.indexOf('/') + 1));
		if (!end.equals(start)) {
			b.append('-');
			t = end.toString();
			b.append(t.substring(t.indexOf('/') + 1));
		}
		return b.toString();
	}
}
