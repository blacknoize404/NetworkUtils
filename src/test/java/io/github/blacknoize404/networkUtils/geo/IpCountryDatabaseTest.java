package io.github.blacknoize404.networkUtils.geo;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class IpCountryDatabaseTest {

    private static final String CSV = """
            1.0.0.0,1.0.0.255,AU
            8.8.8.0,8.8.8.255,US
            "10.0.0.0","10.255.255.255","ZZ"
            88.0.0.0,88.31.255.255,ES
            2001:4860::,2001:4860:ffff:ffff:ffff:ffff:ffff:ffff,US
            2a02:9000::,2a02:91ff:ffff:ffff:ffff:ffff:ffff:ffff,ES
            """;

    private static IpCountryDatabase database() throws IOException {
        return IpCountryDatabase.parse(new BufferedReader(new StringReader(CSV)));
    }

    @Test
    void looksUpIpv4AndIpv6() throws IOException {

        IpCountryDatabase db = database();

        assertEquals(6, db.size());
        assertEquals("US", db.country("8.8.8.8"));
        assertEquals("AU", db.country("1.0.0.1"));
        assertEquals("ES", db.country("88.12.3.4"));
        assertNull(db.country("8.8.9.1"));
        assertNull(db.country("10.1.2.3"), "ZZ es «sin país»");
        assertEquals("US", db.country("2001:4860:4860::8888"));
        assertEquals("ES", db.country("2a02:9010::1"));
        assertEquals("US", db.country("::ffff:8.8.8.8"));
        assertNull(db.country("::1"));
        assertNull(db.country("no-es-una-ip"));
        assertNull(db.country("*"));

    }

    @Test
    void parsesAddressLiteralsWithoutDns() {

        assertArrayEquals(new byte[]{1, 2, 3, 4}, IpCountryDatabase.parseAddress("1.2.3.4"));
        assertNull(IpCountryDatabase.parseAddress("256.1.1.1"));
        assertNull(IpCountryDatabase.parseAddress("example.com"));
        byte[] loopback = new byte[16];
        loopback[15] = 1;
        assertArrayEquals(loopback, IpCountryDatabase.parseAddress("::1"));
        assertArrayEquals(loopback, IpCountryDatabase.parseAddress("::1%3"));
        assertNull(IpCountryDatabase.parseAddress("1::2::3"));

    }

    @Test
    void namesCountries() {
        assertEquals("España", IpCountryDatabase.countryName("ES", Locale.of("es")));
    }

}
