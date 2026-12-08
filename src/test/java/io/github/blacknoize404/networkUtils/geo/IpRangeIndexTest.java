package io.github.blacknoize404.networkUtils.geo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IpRangeIndexTest {

    private static final String CITY = """
            1.0.0.0,1.0.0.255,OC,AU,Queensland,"South Brisbane",-27.4767,153.017
            1.0.1.0,1.0.1.255,AS,CN,Fujian,Fuzhou,26.0614,119.306
            1.0.2.0,1.0.3.255,AS,CN,Fujian,Fuzhou,26.0614,119.306
            8.8.8.0,8.8.8.255,NA,US,California,"Mountain View",37.4223,-122.085
            10.0.0.0,10.255.255.255,ZZ,ZZ,,,0,0
            88.0.0.0,88.0.255.255,EU,ES,"Comunidad de Madrid",Madrid,40.4,-3.7
            223.255.255.0,255.255.255.255,AS,AU,"Washington, D.C.","Odd, place",0,0
            2001:4860::,2001:4860:ffff:ffff:ffff:ffff:ffff:ffff,NA,US,California,"Mountain View",0,0
            2a02:9000::,2a02:91ff:ffff:ffff:ffff:ffff:ffff:ffff,EU,ES,Andalucía,Málaga,0,0
            """;

    private static final String ASN = """
            1.0.0.0,1.0.0.255,13335,"Cloudflare, Inc."
            8.8.8.0,8.8.8.255,15169,"Google LLC"
            2606:4700::,2606:4700:ffff:ffff:ffff:ffff:ffff:ffff,13335,"Cloudflare, Inc."
            """;

    private static Path gzip(Path dir, String name, String csv) throws IOException {

        Path file = dir.resolve(name);
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
            out.write(csv.getBytes(StandardCharsets.UTF_8));
        }
        return file;

    }

    @Test
    void citiesAreFoundThroughTheMappedIndex(@TempDir Path dir) throws IOException {

        Path source = gzip(dir, "dbip-city-lite.csv.gz", CITY);
        Path index = DbIp.indexFile(source);
        assertEquals("dbip-city-lite.idx", index.getFileName().toString());

        try (IpCityDatabase db = IpCityDatabase.open(source, index)) {
            assertEquals(7, db.size(), "los dos rangos contiguos de Fuzhou se funden y ZZ se salta");
            assertEquals(new IpCityDatabase.Location("AU", "Queensland", "South Brisbane"), db.location("1.0.0.7"));
            assertEquals("Fuzhou", db.location("1.0.3.200").city());
            assertEquals("Mountain View, California", db.location("8.8.8.8").place());
            assertEquals("Madrid, Comunidad de Madrid", db.location("88.0.1.1").place());
            assertEquals("Odd, place", db.location("255.255.255.255").city(), "comas entre comillas y el último IPv4");
            assertNull(db.location("10.1.2.3"));
            assertNull(db.location("9.9.9.9"));
            assertNull(db.location("0.0.0.1"));
            assertEquals("Málaga", db.location("2a02:9010::1").city(), "UTF-8");
            assertEquals("Mountain View", db.location("::ffff:8.8.8.8").city());
            assertNull(db.location("::1"));
            assertNull(db.location("no-es-una-ip"));
        }
        assertTrue(IpRangeIndex.isCurrent(source, index));

        // Una edición nueva del CSV invalida el índice
        Files.setLastModifiedTime(source, FileTime.from(Instant.now().plusSeconds(60)));
        assertFalse(IpRangeIndex.isCurrent(source, index));
        try (IpCityDatabase db = IpCityDatabase.open(source, index)) {
            assertEquals("AU", db.location("1.0.0.1").countryCode());
        }
        assertTrue(IpRangeIndex.isCurrent(source, index));

    }

    @Test
    void organizationsAreFound(@TempDir Path dir) throws IOException {

        Path source = gzip(dir, "dbip-asn-lite.csv.gz", ASN);
        try (IpAsnDatabase db = IpAsnDatabase.open(source, DbIp.indexFile(source))) {
            assertEquals(new IpAsnDatabase.Organization(13335, "Cloudflare, Inc."), db.organization("1.0.0.1"));
            assertEquals("AS15169 Google LLC", db.organization("8.8.8.8").toString());
            assertEquals(13335, db.organization("2606:4700:4700::1111").asn());
            assertNull(db.organization("8.8.9.9"));
        }

    }

    @Test
    void contiguousIpv6RangesAcrossTheLow64BitsMerge(@TempDir Path dir) throws IOException {

        String csv = """
                2001:db8::,2001:db8:0:0:ffff:ffff:ffff:ffff,1,"A"
                2001:db8:0:1::,2001:db8:0:1:ffff:ffff:ffff:ffff,1,"A"
                2001:db8:0:2::,2001:db8:0:2::ff,2,"B"
                """;
        Path index = dir.resolve("t.idx");
        IpRangeIndex.build(new java.io.BufferedReader(new java.io.StringReader(csv)), index, IpAsnDatabase::label, 1, 1);
        try (IpRangeIndex ranges = IpRangeIndex.map(index)) {
            assertEquals(2, ranges.size());
            assertEquals(2, ranges.labels());
            assertEquals("1\tA", ranges.lookup("2001:db8:0:1::5"));
            assertEquals("2\tB", ranges.lookup("2001:db8:0:2::1"));
            assertNull(ranges.lookup("2001:db8:0:2::100"));
        }

    }

    @Test
    void labelsSkipUnusableRows() {

        assertNull(IpCityDatabase.label(List.of("1.0.0.0", "1.0.0.255", "OC")));
        assertNull(IpCityDatabase.label(List.of("a", "b", "ZZ", "ZZ", "", "", "0", "0")));
        assertNull(IpAsnDatabase.label(List.of("a", "b", "AS12", "x")));
        assertEquals("12\tx", IpAsnDatabase.label(List.of("a", "b", "12", "x")));

    }

    @Test
    void csvFieldsRespectQuotes() {

        assertEquals(List.of("a", "b, c", "d\"e", ""), DbIp.csvFields("a,\"b, c\",\"d\"\"e\","));

    }

    @Test
    void monthlyEditions(@TempDir Path dir) throws IOException {

        YearMonth dec = YearMonth.of(2026, 12);
        assertEquals(List.of(dec, YearMonth.of(2026, 11)), DbIp.candidates(dec, null));
        assertEquals(List.of(dec), DbIp.candidates(dec, YearMonth.of(2026, 11)));
        assertEquals(List.of(), DbIp.candidates(dec, dec));

        Path db = dir.resolve(DbIp.Product.CITY.fileName());
        assertFalse(DbIp.isDue(db, dec), "lo que no se bajó no se actualiza");
        Files.writeString(db, "x");
        Files.writeString(dir.resolve(db.getFileName() + ".edition"), "2026-11");
        assertEquals(YearMonth.of(2026, 11), DbIp.edition(db));
        assertTrue(DbIp.isDue(db, dec));
        Files.writeString(dir.resolve(db.getFileName() + ".edition"), "2026-12");
        assertFalse(DbIp.isDue(db, dec));
        assertEquals("https://download.db-ip.com/free/dbip-asn-lite-2026-01.csv.gz",
                DbIp.Product.ASN.uri(YearMonth.of(2026, 1)).toString());

    }

}
