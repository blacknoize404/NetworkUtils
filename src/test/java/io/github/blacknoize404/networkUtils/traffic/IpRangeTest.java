package io.github.blacknoize404.networkUtils.traffic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IpRangeTest {

    @ParameterizedTest
    @CsvSource({
            "10.0.0.0/8, 10.0.0.0/8",
            "192.168.1.7/24, 192.168.1.0/24",
            " 172.16.0.0/12 , 172.16.0.0/12",
            "203.0.113.9, 203.0.113.9/32",
            "0.0.0.0/0, 0.0.0.0/0",
            "fc00::/7, fc00::/7",
            "fe80::1%eth0/10, fe80::/10",
            "[2001:db8::1], 2001:db8::1/128",
            "2001:db8:abcd:12::7/64, 2001:db8:abcd:12::/64",
            "::/0, ::/0",
            "::ffff:10.1.2.3/32, 10.1.2.3/32"
    })
    void parsesAndNormalises(String text, String canonical) {
        assertEquals(canonical, IpRange.parse(text).toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "10/8", "10.0/16", "1.2.3.256", "1.2.3.4/33", "::/129", "fe80::/-1",
            "1.2.3.4/", "1.2.3.4/x", "example.com", "1.2.3.4/8/8", "gggg::1", "1.2.3.4.5", "1.2.3.4/0008"})
    void rejectsWhatIsNotALiteralRange(String text) {

        assertThrows(IllegalArgumentException.class, () -> IpRange.parse(text));
        assertTrue(IpRange.tryParse(text).isEmpty());

    }

    @Test
    void rejectsNull() {
        assertThrows(IllegalArgumentException.class, () -> IpRange.parse(null));
    }

    @ParameterizedTest
    @CsvSource({
            "172.16.0.0/12, 172.15.255.255, false",
            "172.16.0.0/12, 172.16.0.0, true",
            "172.16.0.0/12, 172.20.1.1, true",
            "172.16.0.0/12, 172.31.255.255, true",
            "172.16.0.0/12, 172.32.0.0, false",
            "100.64.0.0/10, 100.63.255.255, false",
            "100.64.0.0/10, 100.64.0.0, true",
            "100.64.0.0/10, 100.127.255.255, true",
            "100.64.0.0/10, 100.128.0.0, false",
            "192.168.1.0/24, 192.168.1.255, true",
            "192.168.1.0/24, 192.168.2.0, false",
            "203.0.113.9, 203.0.113.9, true",
            "203.0.113.9, 203.0.113.10, false",
            "0.0.0.0/0, 8.8.8.8, true",
            "0.0.0.0/0, ::1, false",
            "fc00::/7, fc00::1, true",
            "fc00::/7, fdff:ffff::1, true",
            "fc00::/7, fe00::1, false",
            "fc00::/7, fbff::1, false",
            "fe80::/10, fe80::1%en0, true",
            "fe80::/10, febf:ffff::1, true",
            "fe80::/10, fec0::1, false",
            "::/0, 2a00:1450::1, true",
            "::/0, 10.0.0.1, false",
            "10.0.0.0/8, ::ffff:10.9.8.7, true",
            "10.0.0.0/8, [::ffff:10.9.8.7], true",
            "10.0.0.0/8, not-an-ip, false",
            "10.0.0.0/8, 10.1, false"
    })
    void containsRespectsEveryBitOfThePrefix(String range, String address, boolean inside) {
        assertEquals(inside, IpRange.parse(range).contains(address));
    }

    @Test
    void everyPrefixLengthSplitsAtItsBit() {

        // Para cada longitud, la primera dirección fuera del rango es la que cambia justo el bit siguiente al prefijo
        for (int prefix = 1; prefix <= 32; prefix++) {
            IpRange range = IpRange.parse("0.0.0.0/" + prefix);
            long outside = 1L << (32 - prefix);
            long lastInside = outside - 1;
            assertTrue(range.contains(v4(lastInside)), "/" + prefix + " includes its last address");
            assertTrue(range.contains(v4(0)), "/" + prefix + " includes its first address");
            if (outside <= 0xFFFFFFFFL) {
                assertFalse(range.contains(v4(outside)), "/" + prefix + " stops at its boundary");
            }
        }
        for (int prefix = 1; prefix <= 128; prefix++) {
            IpRange range = IpRange.parse("::/" + prefix);
            byte[] boundary = new byte[16];
            boundary[(prefix - 1) / 8] = (byte) (0x80 >>> ((prefix - 1) % 8));
            assertFalse(range.contains(boundary), "::/" + prefix + " excludes the address with its last prefix bit set");
            assertTrue(range.contains(new byte[16]));
        }

    }

    @Test
    void literalNeverResolvesNames() {

        assertTrue(IpRange.literal("localhost").isEmpty());
        assertTrue(IpRange.literal("1.2.3.4").isPresent());
        assertEquals(4, IpRange.literal("::ffff:1.2.3.4").orElseThrow().length);
        assertEquals(16, IpRange.literal("[2001:db8::1%3]").orElseThrow().length);
        assertTrue(IpRange.literal(null).isEmpty());
        assertTrue(IpRange.literal("[]").isEmpty());

    }

    @Test
    void equalRangesAreEqual() {

        assertEquals(IpRange.parse("192.168.1.9/24"), IpRange.parse("192.168.1.0/24"));
        assertEquals(IpRange.parse("192.168.1.9/24").hashCode(), IpRange.parse("192.168.1.0/24").hashCode());
        assertFalse(IpRange.parse("192.168.1.0/24").equals(IpRange.parse("192.168.1.0/25")));
        assertTrue(IpRange.parse("fc00::/7").isIpv6());
        assertEquals(7, IpRange.parse("fc00::/7").prefixLength());

    }

    private static byte[] v4(long value) {
        return new byte[]{(byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value};
    }

}
