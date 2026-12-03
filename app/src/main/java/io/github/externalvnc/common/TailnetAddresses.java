package io.github.externalvnc.common;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.regex.Pattern;

public final class TailnetAddresses {
    private static final String LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?";
    private static final Pattern MAGIC_DNS =
            Pattern.compile(LABEL + "\\." + LABEL + "\\.ts\\.net\\.?", Pattern.CASE_INSENSITIVE);
    private static final Pattern IPV4 = Pattern.compile("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9a-fA-F:.]+");

    private TailnetAddresses() { }

    public static boolean isSupportedHost(String host) {
        if (isMagicDnsName(host)) return true;
        String literal = unbracket(host);
        if (literal.indexOf(':') >= 0 && IPV6.matcher(literal).matches()) {
            try { return new URI("vnc", null, literal, -1, null, null, null).getHost() != null; }
            catch (URISyntaxException invalid) { return false; }
        }
        if (!IPV4.matcher(host).matches()) return false;
        for (String octet : host.split("\\.")) {
            if (Integer.parseInt(octet) > 255) return false;
        }
        return true;
    }

    public static boolean isMagicDnsName(String host) {
        return MAGIC_DNS.matcher(host).matches();
    }

    public static String unbracket(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    public static boolean isNodeAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) return bytes[0] == 100 && (bytes[1] & 0xc0) == 64;
        // Tailscale's IPv6 pool is fd7a:115c:a1e0::/48.
        return bytes.length == 16 && bytes[0] == (byte) 0xfd && bytes[1] == 0x7a
                && bytes[2] == 0x11 && bytes[3] == 0x5c && bytes[4] == (byte) 0xa1
                && bytes[5] == (byte) 0xe0;
    }
}
