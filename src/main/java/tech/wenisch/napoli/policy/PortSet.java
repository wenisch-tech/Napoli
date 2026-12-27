package tech.wenisch.napoli.policy;

import tech.wenisch.napoli.model.Protocol;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/** An immutable set of (protocol, port) pairs, stored as sorted disjoint ranges. */
public final class PortSet {

    private static final int SPAN = 65536;

    public static final PortSet EMPTY = new PortSet(new int[0]);
    public static final PortSet ALL = new PortSet(new int[]{0, 3 * SPAN - 1});
    /** What decides whether traffic counts as allowed or blocked overall; SCTP is rarely named. */
    public static final PortSet TCP_UDP = new PortSet(new int[]{0, 2 * SPAN - 1});

    /** Pairs of inclusive bounds. */
    private final int[] ranges;

    private PortSet(int[] ranges) {
        this.ranges = ranges;
    }

    public static PortSet protocol(Protocol protocol) {
        return range(protocol, 0, SPAN - 1);
    }

    public static PortSet of(Protocol protocol, int port) {
        return range(protocol, port, port);
    }

    public static PortSet range(Protocol protocol, int from, int to) {
        int low = Math.max(0, from);
        int high = Math.min(SPAN - 1, to);
        if (high < low) {
            return EMPTY;
        }
        int offset = protocol.ordinal() * SPAN;
        return new PortSet(new int[]{offset + low, offset + high});
    }

    public boolean isEmpty() {
        return ranges.length == 0;
    }

    public boolean contains(Protocol protocol, int port) {
        int value = protocol.ordinal() * SPAN + port;
        for (int i = 0; i < ranges.length; i += 2) {
            if (value >= ranges[i] && value <= ranges[i + 1]) {
                return true;
            }
        }
        return false;
    }

    public boolean covers(PortSet other) {
        return other.minus(this).isEmpty();
    }

    public PortSet union(PortSet other) {
        if (other.isEmpty()) {
            return this;
        }
        if (isEmpty()) {
            return other;
        }
        int[] out = new int[ranges.length + other.ranges.length];
        int size = 0;
        int i = 0;
        int j = 0;
        while (i < ranges.length || j < other.ranges.length) {
            boolean fromThis = j >= other.ranges.length || (i < ranges.length && ranges[i] <= other.ranges[j]);
            int low = fromThis ? ranges[i] : other.ranges[j];
            int high = fromThis ? ranges[i + 1] : other.ranges[j + 1];
            if (fromThis) {
                i += 2;
            } else {
                j += 2;
            }
            if (size > 0 && low <= out[size - 1] + 1) {
                out[size - 1] = Math.max(out[size - 1], high);
            } else {
                out[size++] = low;
                out[size++] = high;
            }
        }
        return new PortSet(Arrays.copyOf(out, size));
    }

    public PortSet intersect(PortSet other) {
        int[] out = new int[ranges.length + other.ranges.length];
        int size = 0;
        int i = 0;
        int j = 0;
        while (i < ranges.length && j < other.ranges.length) {
            int low = Math.max(ranges[i], other.ranges[j]);
            int high = Math.min(ranges[i + 1], other.ranges[j + 1]);
            if (low <= high) {
                out[size++] = low;
                out[size++] = high;
            }
            if (ranges[i + 1] < other.ranges[j + 1]) {
                i += 2;
            } else {
                j += 2;
            }
        }
        return new PortSet(Arrays.copyOf(out, size));
    }

    public PortSet minus(PortSet other) {
        if (isEmpty() || other.isEmpty()) {
            return this;
        }
        int[] out = new int[ranges.length + other.ranges.length];
        int size = 0;
        for (int i = 0; i < ranges.length; i += 2) {
            int low = ranges[i];
            int high = ranges[i + 1];
            for (int j = 0; j < other.ranges.length && low <= high; j += 2) {
                if (other.ranges[j + 1] < low || other.ranges[j] > high) {
                    continue;
                }
                if (other.ranges[j] > low) {
                    out[size++] = low;
                    out[size++] = other.ranges[j] - 1;
                }
                low = other.ranges[j + 1] + 1;
            }
            if (low <= high) {
                out[size++] = low;
                out[size++] = high;
            }
        }
        return new PortSet(Arrays.copyOf(out, size));
    }

    /** For people: "all ports", "TCP 80, 443; UDP 53". */
    public String describe() {
        if (isEmpty()) {
            return "no ports";
        }
        if (covers(TCP_UDP)) {
            return "all ports";
        }
        List<String> parts = new ArrayList<>();
        for (Protocol protocol : Protocol.values()) {
            PortSet own = intersect(protocol(protocol));
            if (own.isEmpty()) {
                continue;
            }
            if (own.equals(protocol(protocol))) {
                parts.add("all " + protocol);
                continue;
            }
            List<String> numbers = new ArrayList<>();
            int offset = protocol.ordinal() * SPAN;
            for (int i = 0; i < own.ranges.length; i += 2) {
                int low = own.ranges[i] - offset;
                int high = own.ranges[i + 1] - offset;
                numbers.add(low == high ? String.valueOf(low) : low + "-" + high);
            }
            String listed = numbers.stream().limit(6).collect(Collectors.joining(", "));
            parts.add(protocol + " " + listed + (numbers.size() > 6 ? " and more" : ""));
        }
        return String.join("; ", parts);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PortSet set && Arrays.equals(ranges, set.ranges);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(ranges);
    }

    @Override
    public String toString() {
        return describe();
    }
}
