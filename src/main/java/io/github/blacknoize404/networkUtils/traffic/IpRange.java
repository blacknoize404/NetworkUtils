package io.github.blacknoize404.networkUtils.traffic;

import io.github.blacknoize404.networkUtils.connections.ConnectionParsers;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Un rango de direcciones en notación CIDR ({@code 192.168.0.0/16}, {@code fc00::/7}) o una sola
 * dirección ({@code 10.1.2.3}, equivalente a {@code /32}; {@code ::1}, a {@code /128}). Nunca consulta el DNS:
 * solo acepta literales. Las IPv4 deben ir en la forma de cuatro números ({@code 10/8} no vale, porque Java
 * leería {@code 10} como {@code 0.0.0.10}). Los bits de host que sobren se ignoran: {@code 192.168.1.7/24}
 * es {@code 192.168.1.0/24}. Las IPv4 mapeadas en IPv6 ({@code ::ffff:10.0.0.1}) se tratan como IPv4.
 */
public final class IpRange {

    private static final Pattern DOTTED_QUAD = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

    private final byte[] network;
    private final int prefix;

    private IpRange(byte[] network, int prefix) {

        this.network = network;
        this.prefix = prefix;
        // Se ponen a cero los bits de host para que contains() solo mire los de red
        for (int bit = prefix; bit < network.length * 8; bit++) {
            network[bit / 8] &= (byte) ~(0x80 >>> (bit % 8));
        }

    }

    /**
     * Lee un rango; acepta espacios alrededor, corchetes en IPv6 y el sufijo de zona ({@code fe80::1%eth0}).
     *
     * @throws IllegalArgumentException si no es un literal IP o el prefijo no cabe en la familia
     */
    public static IpRange parse(String text) {

        if (text == null) {
            throw new IllegalArgumentException("Empty range");
        }
        String value = text.strip();
        int slash = value.indexOf('/');
        String address = slash >= 0 ? value.substring(0, slash).strip() : value;
        byte[] bytes = literal(address)
                .orElseThrow(() -> new IllegalArgumentException("Not an IP address: " + text));
        int length = bytes.length * 8;
        int prefix = length;
        if (slash >= 0) {
            String digits = value.substring(slash + 1).strip();
            if (digits.isEmpty() || !digits.chars().allMatch(Character::isDigit) || digits.length() > 3) {
                throw new IllegalArgumentException("Bad prefix length: " + text);
            }
            prefix = Integer.parseInt(digits);
            if (prefix > length) {
                throw new IllegalArgumentException("Prefix too long for the address family: " + text);
            }
        }
        return new IpRange(bytes, prefix);

    }

    /** Como {@link #parse(String)}, pero vacío en vez de excepción. */
    public static Optional<IpRange> tryParse(String text) {

        try {
            return Optional.of(parse(text));
        } catch (IllegalArgumentException _) {
            return Optional.empty();
        }

    }

    /**
     * Los bytes de un literal IP (4 u 16; las IPv4 mapeadas se devuelven como 4), o vacío si no lo es.
     * Quita corchetes y el sufijo de zona. No resuelve nombres.
     */
    public static Optional<byte[]> literal(String text) {

        if (text == null) {
            return Optional.empty();
        }
        String value = text.strip();
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        int zone = value.indexOf('%');
        if (zone >= 0) {
            value = value.substring(0, zone);
        }
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (value.indexOf(':') < 0 && !DOTTED_QUAD.matcher(value).matches()) {
            return Optional.empty();
        }
        try {
            InetAddress address = InetAddress.ofLiteral(value);
            byte[] bytes = address.getAddress();
            return Optional.of(address instanceof Inet4Address && bytes.length == 16
                    ? Arrays.copyOfRange(bytes, 12, 16) : bytes);
        } catch (IllegalArgumentException _) {
            return Optional.empty();
        }

    }

    /** Si la dirección (literal) está dentro del rango; falso si no es un literal o es de la otra familia. */
    public boolean contains(String address) {
        return literal(address).map(this::contains).orElse(false);
    }

    /** Si los bytes (4 u 16) están dentro del rango; falso si son de la otra familia. */
    public boolean contains(byte[] address) {

        if (address == null || address.length != network.length) {
            return false;
        }
        int full = prefix / 8;
        for (int i = 0; i < full; i++) {
            if (address[i] != network[i]) {
                return false;
            }
        }
        int rest = prefix % 8;
        if (rest == 0) {
            return true;
        }
        int mask = (0xFF << (8 - rest)) & 0xFF;
        return (address[full] & mask) == (network[full] & 0xFF);

    }

    /** Si es un rango IPv6. */
    public boolean isIpv6() {
        return network.length == 16;
    }

    public int prefixLength() {
        return prefix;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof IpRange range && range.prefix == prefix && Arrays.equals(range.network, network);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(network) + prefix;
    }

    /** La forma canónica: la red y el prefijo ({@code 192.168.0.0/16}, {@code fc00::/7}). */
    @Override
    public String toString() {

        return ConnectionParsers.address(network) + "/" + prefix;

    }

}
