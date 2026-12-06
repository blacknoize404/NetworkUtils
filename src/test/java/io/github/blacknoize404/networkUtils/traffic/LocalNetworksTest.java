package io.github.blacknoize404.networkUtils.traffic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalNetworksTest {

    @ParameterizedTest
    @CsvSource({
            "10.0.0.1, LOCAL",
            "10.255.255.255, LOCAL",
            "172.16.5.4, LOCAL",
            "172.32.0.1, INTERNET",
            "192.168.1.1, LOCAL",
            "192.169.0.1, INTERNET",
            "169.254.10.20, LOCAL",
            "224.0.0.251, LOCAL",
            "239.255.255.250, LOCAL",
            "255.255.255.255, LOCAL",
            "100.64.0.1, INTERNET",
            "100.100.100.100, INTERNET",
            "8.8.8.8, INTERNET",
            "142.250.184.14, INTERNET",
            "127.0.0.1, LOOPBACK",
            "127.8.9.10, LOOPBACK",
            "::1, LOOPBACK",
            "[::1], LOOPBACK",
            "fd12:3456::1, LOCAL",
            "fc00::1, LOCAL",
            "fe80::1c2b:3cff:fe4d:5e6f%en0, LOCAL",
            "ff02::fb, LOCAL",
            "2a00:1450:4001:82b::200e, INTERNET",
            "::ffff:192.168.0.10, LOCAL",
            "::ffff:8.8.4.4, INTERNET",
            "::ffff:127.0.0.1, LOOPBACK",
            "0.0.0.0, UNKNOWN",
            "::, UNKNOWN",
            "*, UNKNOWN",
            "router.local, UNKNOWN"
    })
    void classifiesTheStandardRanges(String address, LocalNetworks.Scope scope) {
        assertEquals(scope, LocalNetworks.standard().scope(address));
    }

    @Test
    void emptyAndNullAreUnknown() {

        assertEquals(LocalNetworks.Scope.UNKNOWN, LocalNetworks.standard().scope(""));
        assertEquals(LocalNetworks.Scope.UNKNOWN, LocalNetworks.standard().scope(null));

    }

    @Test
    void cgnatIsOnlyLocalWhenAdded() {

        assertFalse(LocalNetworks.standard().isLocal("100.70.1.2"));
        assertTrue(LocalNetworks.of(List.of(LocalNetworks.CGNAT)).isLocal("100.70.1.2"));

    }

    @Test
    void extraRangesAddToTheStandardOnes() {

        LocalNetworks networks = LocalNetworks.of(LocalNetworks.parseRanges("203.0.113.0/24, 2001:db8::/32").ranges());

        assertTrue(networks.isLocal("203.0.113.77"));
        assertTrue(networks.isLocal("2001:db8:1::5"));
        assertTrue(networks.isLocal("192.168.0.1"));
        assertFalse(networks.isLocal("203.0.114.1"));
        assertEquals(2, networks.extra().size());

    }

    @Test
    void ownAddressesCountAsThisMachine() {

        LocalNetworks networks = LocalNetworks.standard().withOwnAddresses(Set.of("192.168.1.23", "2a02:8109::5", "junk"));

        assertEquals(LocalNetworks.Scope.LOOPBACK, networks.scope("192.168.1.23"));
        assertEquals(LocalNetworks.Scope.LOOPBACK, networks.scope("2a02:8109:0:0::5"));
        assertEquals(LocalNetworks.Scope.LOCAL, networks.scope("192.168.1.24"));
        assertEquals(3, networks.ownAddresses().size());

    }

    @Test
    void parseRangesKeepsTheValidAndReportsTheRest() {

        LocalNetworks.Ranges ranges = LocalNetworks.parseRanges(" 100.64.0.0/10 ;10/8,  bad ,192.0.2.1\n2001:db8::/129 100.64.0.0/10 ,,");

        assertEquals(List.of(IpRange.parse("100.64.0.0/10"), IpRange.parse("192.0.2.1")), ranges.ranges());
        assertEquals(List.of("10/8", "bad", "2001:db8::/129"), ranges.invalid());
        assertTrue(LocalNetworks.parseRanges(null).ranges().isEmpty());
        assertTrue(LocalNetworks.parseRanges("   ").invalid().isEmpty());

    }

    @Test
    void ownAddressesOfThisMachineCanBeRead() {

        Set<String> own = LocalNetworks.currentOwnAddresses();
        assertNotNull(own);
        own.forEach(address -> assertFalse(address.contains("%"), address));

    }

}
