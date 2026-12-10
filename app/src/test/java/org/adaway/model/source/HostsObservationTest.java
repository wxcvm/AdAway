package org.adaway.model.source;

import java.io.StringReader;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;
import static org.junit.Assert.*;

public class HostsObservationTest {
    @Test public void matchesExactAliasesAndBothFamilies() throws Exception {
        String text = "127.0.0.2 other.test T.CO. # comment\n"
                + "fd6b:2a91:84f0::2 t.co\n"
                + "127.0.0.2 t.co\n"
                + "0.0.0.0 sub.t.co nott.co # t.co\n"
                + "not-an-ip t.co\n";
        assertEquals(Arrays.asList("127.0.0.2", "fd6b:2a91:84f0::2"),
                HostsObservation.inspect(new StringReader(text), "t.co"));
        assertEquals(Collections.emptyList(),
                HostsObservation.inspect(new StringReader(text), "missing.test"));
    }
    @Test(expected = java.io.IOException.class)
    public void oversizedLineIsUnavailableRatherThanFalseAbsence() throws Exception {
        char[] chars = new char[65537];
        Arrays.fill(chars, 'a');
        HostsObservation.inspect(new StringReader(new String(chars)), "t.co");
    }
}
