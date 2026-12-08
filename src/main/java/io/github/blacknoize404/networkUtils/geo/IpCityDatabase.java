package io.github.blacknoize404.networkUtils.geo;

import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * La ciudad de una dirección IP, con la base libre «IP to City Lite» de DB-IP ({@link DbIp.Product#CITY},
 * licencia CC BY 4.0: hay que mostrar {@link DbIp#ATTRIBUTION}).
 * <p>
 * La base tiene millones de rangos: no se carga en memoria sino en un {@link IpRangeIndex} que se construye
 * la primera vez (unos segundos y un archivo de unos 100 MB junto al CSV) y luego se proyecta desde disco.
 * Las coordenadas no se guardan.
 */
public final class IpCityDatabase implements AutoCloseable {

    /** Dónde está una dirección: el código ISO del país, la región (provincia, estado) y la ciudad. */
    public record Location(String countryCode, String region, String city) {

        /** «Ciudad, región», sin repetir la región si se llama igual que la ciudad, ni partes vacías. */
        public String place() {

            if (region.isEmpty() || region.equalsIgnoreCase(city)) {
                return city;
            }
            return city.isEmpty() ? region : city + ", " + region;

        }
    }

    private final IpRangeIndex index;

    private IpCityDatabase(IpRangeIndex index) {
        this.index = index;
    }

    /**
     * Abre la base bajada en {@code source} usando (o construyendo) su índice en {@code index}. Puede tardar
     * la primera vez: debe ir fuera del hilo de la interfaz.
     */
    public static IpCityDatabase open(Path source, Path index) throws IOException {
        return new IpCityDatabase(IpRangeIndex.open(source, index, IpCityDatabase::label));
    }

    /** {@code inicio,fin,continente,país,región,ciudad,latitud,longitud} → {@code país\tregión\tciudad}. */
    static @Nullable String label(List<String> fields) {

        if (fields.size() < 6) {
            return null;
        }
        String country = fields.get(3).trim();
        if (country.equals("ZZ")) {
            return null;
        }
        return country + '\t' + fields.get(4).trim() + '\t' + fields.get(5).trim();

    }

    /** El lugar de {@code address}, o null si no está en la base o no es una dirección. */
    public @Nullable Location location(String address) {

        String label = index.lookup(address);
        if (label == null) {
            return null;
        }
        String[] parts = label.split("\t", -1);
        return parts.length < 3 ? null : new Location(parts[0], parts[1], parts[2]);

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
