package org.adaway.model.source;

import com.google.common.net.InetAddresses;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Reads exact aliases from the observed Hosts file, without resolving any hostname. */
public final class HostsObservation {
    private HostsObservation() {}
    public static List<String> inspect(Reader input, String host) throws IOException {
        String target = DomainSourceParser.canonicalDomain(host);
        if (target == null) throw new IllegalArgumentException("Invalid host");
        BufferedReader reader = new BufferedReader(input);
        Set<String> matches = new LinkedHashSet<>();
        long total = 0;
        String line;
        while ((line = reader.readLine()) != null) {
            total += line.length() + 1L;
            if (total > BoundedSourceImport.MAX_CHARACTERS || line.length() > 65536)
                throw new IOException("Hosts observation exceeds bounds");
            int comment = line.indexOf('#');
            if (comment >= 0) line = line.substring(0, comment);
            String[] fields = line.trim().split("\\s+");
            if (fields.length < 2 || !InetAddresses.isInetAddress(fields[0])) continue;
            for (int i = 1; i < fields.length; i++) {
                if (target.equals(DomainSourceParser.canonicalDomain(fields[i]))) {
                    matches.add(InetAddresses.toAddrString(InetAddresses.forString(fields[0])));
                    if (matches.size() > 64) throw new IOException("Too many matching Hosts addresses");
                    break;
                }
            }
        }
        return new ArrayList<>(matches);
    }
}
