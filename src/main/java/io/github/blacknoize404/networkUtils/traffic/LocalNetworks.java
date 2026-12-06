package io.github.blacknoize404.networkUtils.traffic;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Qué direcciones son de la red local: las privadas y de enlace estándar más los rangos que añada el usuario.
 * Sirve para separar el tráfico que nunca sale a Internet (la impresora, el NAS, otro equipo de casa) del que
 * cuenta para la cuota del proveedor.
 * <p>
 * Los rangos estándar son {@code 10.0.0.0/8}, {@code 172.16.0.0/12}, {@code 192.168.0.0/16} (RFC 1918),
 * {@code 169.254.0.0/16} (enlace local), {@code 224.0.0.0/4} (multidifusión), {@code 255.255.255.255}
 * (difusión), {@code fc00::/7} (ULA), {@code fe80::/10} (enlace local) y {@code ff00::/8} (multidifusión).
 * {@code 100.64.0.0/10} (CGNAT, RFC 6598) <b>no</b> cuenta como local: son direcciones del lado del proveedor
 * — su tráfico pasa por él y suele contar para la cuota — y también las usan redes superpuestas como Tailscale,
 * cuyo tráfico cruza Internet. Quien lo quiera como local puede añadirlo a mano.
 * <p>
 * El bucle local ({@code 127.0.0.0/8}, {@code ::1}) y las direcciones del propio equipo son aparte
 * ({@link Scope#LOOPBACK}): ese tráfico no pasa por ningún adaptador, así que no hay nada que restar de sus
 * contadores.
 */
public final class LocalNetworks {

    /** Dónde está una dirección respecto a este equipo. */
    public enum Scope {
        /** El propio equipo: el bucle local o una dirección de sus adaptadores. No toca la red. */
        LOOPBACK,
        /** La red local: rangos privados, de enlace, multidifusión, difusión o los añadidos. */
        LOCAL,
        /** Todo lo demás: lo que sale por el proveedor. */
        INTERNET,
        /** No es un literal IP, o es la dirección sin especificar ({@code 0.0.0.0}, {@code ::}). */
        UNKNOWN
    }

    /** Los rangos que siempre son locales (véase la descripción de la clase). */
    public static final List<IpRange> STANDARD = List.of(
            IpRange.parse("10.0.0.0/8"),
            IpRange.parse("172.16.0.0/12"),
            IpRange.parse("192.168.0.0/16"),
            IpRange.parse("169.254.0.0/16"),
            IpRange.parse("224.0.0.0/4"),
            IpRange.parse("255.255.255.255/32"),
            IpRange.parse("fc00::/7"),
            IpRange.parse("fe80::/10"),
            IpRange.parse("ff00::/8"));

    /** El rango del CGNAT, que por defecto no es local; para quien quiera añadirlo. */
    public static final IpRange CGNAT = IpRange.parse("100.64.0.0/10");

    private static final List<IpRange> LOOPBACK_RANGES = List.of(IpRange.parse("127.0.0.0/8"), IpRange.parse("::1/128"));

    /** El resultado de leer una lista de rangos escrita por el usuario: los válidos y lo que no se entendió. */
    public record Ranges(List<IpRange> ranges, List<String> invalid) {

        public Ranges {
            ranges = List.copyOf(ranges);
            invalid = List.copyOf(invalid);
        }

    }

    private final List<IpRange> extra;
    private final Set<String> ownAddresses;
    private final List<byte[]> own;

    private LocalNetworks(List<IpRange> extra, Collection<String> ownAddresses) {

        this.extra = List.copyOf(extra);
        this.ownAddresses = Set.copyOf(ownAddresses);
        List<byte[]> bytes = new ArrayList<>();
        for (String address : ownAddresses) {
            IpRange.literal(address).ifPresent(bytes::add);
        }
        this.own = List.copyOf(bytes);

    }

    /** Solo los rangos estándar, sin direcciones propias conocidas. */
    public static LocalNetworks standard() {
        return new LocalNetworks(List.of(), List.of());
    }

    /** Los estándar más {@code extra}. */
    public static LocalNetworks of(List<IpRange> extra) {
        return new LocalNetworks(extra, List.of());
    }

    /** La misma clasificación sabiendo cuáles son las direcciones de este equipo (que pasan a {@link Scope#LOOPBACK}). */
    public LocalNetworks withOwnAddresses(Collection<String> addresses) {
        return new LocalNetworks(extra, addresses);
    }

    /** Los rangos añadidos a los estándar. */
    public List<IpRange> extra() {
        return extra;
    }

    public Set<String> ownAddresses() {
        return ownAddresses;
    }

    /**
     * Lee rangos separados por comas, punto y coma o espacios ({@code "100.64.0.0/10, 203.0.113.7"}). Los que no
     * se entienden se devuelven aparte, tal cual, para poder señalarlos.
     */
    public static Ranges parseRanges(String text) {

        List<IpRange> ranges = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        if (text != null) {
            for (String part : text.split("[,;\\s]+")) {
                if (part.isBlank()) {
                    continue;
                }
                Optional<IpRange> range = IpRange.tryParse(part);
                if (range.isPresent()) {
                    if (!ranges.contains(range.get())) {
                        ranges.add(range.get());
                    }
                } else {
                    invalid.add(part.strip());
                }
            }
        }
        return new Ranges(ranges, invalid);

    }

    /** Dónde está {@code address} (un literal IP, con o sin corchetes y zona). */
    public Scope scope(String address) {

        Optional<byte[]> literal = IpRange.literal(address);
        if (literal.isEmpty()) {
            return Scope.UNKNOWN;
        }
        byte[] bytes = literal.get();
        if (allZero(bytes)) {
            return Scope.UNKNOWN;
        }
        for (IpRange range : LOOPBACK_RANGES) {
            if (range.contains(bytes)) {
                return Scope.LOOPBACK;
            }
        }
        for (byte[] mine : own) {
            if (java.util.Arrays.equals(mine, bytes)) {
                return Scope.LOOPBACK;
            }
        }
        for (IpRange range : STANDARD) {
            if (range.contains(bytes)) {
                return Scope.LOCAL;
            }
        }
        for (IpRange range : extra) {
            if (range.contains(bytes)) {
                return Scope.LOCAL;
            }
        }
        return Scope.INTERNET;

    }

    /** Si {@code address} es de la red local (no cuenta el propio equipo). */
    public boolean isLocal(String address) {
        return scope(address) == Scope.LOCAL;
    }

    private static boolean allZero(byte[] bytes) {

        for (byte b : bytes) {
            if (b != 0) {
                return false;
            }
        }
        return true;

    }

    /**
     * Las direcciones de los adaptadores de este equipo en este momento (sin zona). Cambian al cambiar de red,
     * así que conviene volver a leerlas de vez en cuando. Vacío si el sistema no las da.
     */
    public static Set<String> currentOwnAddresses() {

        Set<String> addresses = new HashSet<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nic = interfaces.nextElement();
                Enumeration<InetAddress> own = nic.getInetAddresses();
                while (own.hasMoreElements()) {
                    String text = own.nextElement().getHostAddress();
                    int zone = text.indexOf('%');
                    addresses.add(zone >= 0 ? text.substring(0, zone) : text);
                }
            }
        } catch (SocketException | RuntimeException _) {
            // Sin la lista se clasifica igual; solo se pierde reconocer las direcciones propias.
        }
        return addresses;

    }

}
