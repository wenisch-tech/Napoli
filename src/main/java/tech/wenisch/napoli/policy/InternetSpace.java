package tech.wenisch.napoli.policy;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;

/**
 * "The internet" is public address space without the internal ranges. It is cut at every block a
 * policy mentions, so that all addresses inside one piece are treated alike by every rule.
 */
public final class InternetSpace {

    public static final List<String> DEFAULT_INTERNAL = List.of(
            "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12",
            "192.168.0.0/16", "224.0.0.0/4", "240.0.0.0/4",
            "::/128", "::1/128", "fc00::/7", "fe80::/10", "ff00::/8");

    private InternetSpace() {
    }

    public static List<IpRange> pieces(Collection<String> internal, Collection<IpRange> boundaries, boolean includeV6) {
        List<IpRange> result = new ArrayList<>(cut(internal, boundaries, false));
        if (includeV6) {
            result.addAll(cut(internal, boundaries, true));
        }
        return result;
    }

    private static List<IpRange> cut(Collection<String> internal, Collection<IpRange> boundaries, boolean v6) {
        BigInteger first = v6 ? BigInteger.TWO.pow(125) : BigInteger.ZERO;
        BigInteger last = v6
                ? BigInteger.TWO.pow(126).subtract(BigInteger.ONE)
                : BigInteger.TWO.pow(32).subtract(BigInteger.ONE);

        List<IpRange> excluded = internal.stream().map(IpRange::parseRequired).filter(r -> r.v6() == v6).toList();
        TreeSet<BigInteger> starts = new TreeSet<>();
        starts.add(first);
        for (List<IpRange> ranges : List.of(excluded, boundaries.stream().filter(r -> r.v6() == v6).toList())) {
            for (IpRange range : ranges) {
                starts.add(range.low());
                starts.add(range.high().add(BigInteger.ONE));
            }
        }

        List<IpRange> pieces = new ArrayList<>();
        for (BigInteger start : starts) {
            if (start.compareTo(first) < 0 || start.compareTo(last) > 0) {
                continue;
            }
            BigInteger next = starts.higher(start);
            BigInteger end = next == null || next.compareTo(last) > 0 ? last : next.subtract(BigInteger.ONE);
            IpRange piece = new IpRange(start, end, v6);
            if (excluded.stream().noneMatch(e -> e.contains(piece))) {
                pieces.add(piece);
            }
        }
        return pieces;
    }
}
