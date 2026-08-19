package jp.saiyu.sweather.disaster.collector;

import static org.assertj.core.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SafeXmlTest {
    @Test
    void readsAtomWithoutResolvingAnything() {
        byte[] xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <feed xmlns="http://www.w3.org/2005/Atom"><entry><id>x1</id><updated>2026-08-16T00:00:00Z</updated>
                <link href="https://www.data.jma.go.jp/developer/xml/data/test.xml"/></entry></feed>
                """.getBytes(StandardCharsets.UTF_8);
        assertThat(SafeXml.atomEntries(xml)).containsExactly(new SafeXml.AtomEntry("x1",
                "https://www.data.jma.go.jp/developer/xml/data/test.xml", "2026-08-16T00:00:00Z"));
    }

    @Test
    void rejectsDtdAndExternalEntities() {
        byte[] xml = """
                <?xml version="1.0"?><!DOCTYPE feed [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <feed xmlns="http://www.w3.org/2005/Atom"><entry><id>&xxe;</id><link href="https://example.invalid"/></entry></feed>
                """.getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> SafeXml.atomEntries(xml)).isInstanceOf(IllegalArgumentException.class);
    }
}
