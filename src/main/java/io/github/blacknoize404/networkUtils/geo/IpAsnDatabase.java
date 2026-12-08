package io.github.blacknoize404.networkUtils.geo;

import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * El sistema autónomo (ASN) y la organización de una dirección IP, con la base libre «IP to ASN Lite» de
 * DB-IP ({@link DbIp.Product#ASN}, licencia CC BY 4.0: hay que mostrar {@link DbIp#ATTRIBUTION}). Se lee a
 * través de un {@link IpRangeIndex}, como la de ciudades.
 */
public final class IpAsnDatabase implements AutoCloseable {

    /** El número de sistema autónomo y el nombre de la organización que lo opera. */
    public record Organization(long asn, String name) {

        /** {@code AS13335 Cloudflare, Inc.} */
        @Override
        public String toString() {
            return name.isEmpty() ? "AS" + asn : "AS" + asn + " " + name;
        }
    }

    private final IpRangeIndex index;

    private IpAsnDatabase(IpRangeIndex index) {
        this.index = index;
    }

    /** Abre la base bajada en {@code source} usando (o construyendo) su índice en {@code index}. */
    public static IpAsnDatabase open(Path source, Path index) throws IOException {
        return new IpAsnDatabase(IpRangeIndex.open(source, index, IpAsnDatabase::label));
    }

    /** {@code inicio,fin,número,organización} → {@code número\torganización}. */
    static @Nullable String label(List<String> fields) {

        if (fields.size() < 4) {
            return null;
        }
        String asn = fields.get(2).trim();
        if (asn.isEmpty() || !asn.chars().allMatch(Character::isDigit) || asn.length() > 10) {
            return null;
        }
        return asn + '\t' + fields.get(3).trim();

    }

    /** La organización de {@code address}, o null si no está en la base o no es una dirección. */
    public @Nullable Organization organization(String address) {

        String label = index.lookup(address);
        if (label == null) {
            return null;
        }
        int tab = label.indexOf('\t');
        try {
            return new Organization(Long.parseLong(tab < 0 ? label : label.substring(0, tab)),
                    tab < 0 ? "" : label.substring(tab + 1));
        } catch (NumberFormatException e) {
            return null;
        }

    }

    /** Cuántos rangos hay en el índice. */
    public int size() {
        return index.size();
    }

    @Override
    public void close() {
        index.close();
    }

}
