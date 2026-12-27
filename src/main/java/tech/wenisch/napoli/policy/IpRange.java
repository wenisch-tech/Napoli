package tech.wenisch.napoli.policy;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/** A contiguous block of IPv4 or IPv6 addresses. */
public record IpRange(BigInteger low, BigInteger high, boolean v6) {

    private static final Pattern V4 = Pattern.compile("(\\d{1,3}\\.){3}\\d{1,3}(/\\d{1,2})?");
    private static final Pattern V6 = Pattern.compile("[0-9a-fA-F:.]*:[0-9a-fA-F:.]*(/\\d{1,3})?");

    /** Parses an address or CIDR block without ever resolving a host name; null when it is neither. */
    public static IpRange parse(String value) {
        if (value == null || !(V4.matcher(value).matches() || V6.matcher(value).matches())) {
            return null;
        }
        int slash = value.indexOf('/');
        try {
            byte[] address = InetAddress.getByName(slash < 0 ? value : value.substring(0, slash)).getAddress();
            int bits = address.length * 8;
            int prefix = slash < 0 ? bits : Integer.parseInt(value.substring(slash + 1));
            if (prefix > bits) {
                return null;
            }
            BigInteger hostMask = BigInteger.ONE.shiftLeft(bits - prefix).subtract(BigInteger.ONE);
            BigInteger low = new BigInteger(1, address).andNot(hostMask);
            return new IpRange(low, low.or(hostMask), address.length == 16);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    public static IpRange parseRequired(String value) {
        IpRange range = parse(value);
        if (range == null) {
            throw new IllegalArgumentException("Not an address or CIDR block: " + value);
        }
        return range;
    }

    public boolean contains(IpRange other) {
        return v6 == other.v6 && low.compareTo(other.low) <= 0 && high.compareTo(other.high) >= 0;
    }

    public boolean containsAddress(String address) {
        IpRange other = parse(address);
        return other != null && contains(other);
    }
}
