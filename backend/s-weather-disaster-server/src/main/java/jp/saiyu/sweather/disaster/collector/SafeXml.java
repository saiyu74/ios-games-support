package jp.saiyu.sweather.disaster.collector;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

public final class SafeXml {
    private static final int MAX_DEPTH = 64;
    private static final int MAX_ELEMENTS = 100_000;

    private SafeXml() {}

    public static List<AtomEntry> atomEntries(byte[] xml) {
        XMLInputFactory factory = factory();
        List<AtomEntry> entries = new ArrayList<>();
        try {
            XMLStreamReader reader = factory.createXMLStreamReader(new ByteArrayInputStream(xml), "UTF-8");
            int depth = 0;
            int elements = 0;
            String id = null;
            String link = null;
            String updated = null;
            boolean inEntry = false;
            while (reader.hasNext()) {
                int type = reader.next();
                if (type == XMLStreamConstants.START_ELEMENT) {
                    depth++;
                    if (++elements > MAX_ELEMENTS || depth > MAX_DEPTH) throw new XMLStreamException("XML limit exceeded");
                    String local = reader.getLocalName();
                    if ("entry".equals(local)) { inEntry = true; id = null; link = null; updated = null; }
                    else if (inEntry && "id".equals(local)) { id = reader.getElementText().trim(); depth--; }
                    else if (inEntry && "updated".equals(local)) { updated = reader.getElementText().trim(); depth--; }
                    else if (inEntry && "link".equals(local)) link = reader.getAttributeValue(null, "href");
                } else if (type == XMLStreamConstants.END_ELEMENT) {
                    if ("entry".equals(reader.getLocalName())) {
                        if (id != null && link != null) entries.add(new AtomEntry(id, link, updated));
                        inEntry = false;
                    }
                    depth--;
                } else if (type == XMLStreamConstants.DTD || type == XMLStreamConstants.ENTITY_REFERENCE) {
                    throw new XMLStreamException("DTD and entities are forbidden");
                }
            }
            reader.close();
            return List.copyOf(entries);
        } catch (XMLStreamException e) {
            throw new IllegalArgumentException("Unsafe or invalid XML", e);
        }
    }

    public static BulletinMetadata bulletinMetadata(byte[] xml) {
        XMLInputFactory factory = factory();
        try {
            XMLStreamReader reader = factory.createXMLStreamReader(new ByteArrayInputStream(xml), "UTF-8");
            String controlTitle = null;
            String eventId = null;
            String serial = null;
            String reportDateTime = null;
            String infoType = null;
            int depth = 0;
            int elements = 0;
            while (reader.hasNext()) {
                int type = reader.next();
                if (type == XMLStreamConstants.START_ELEMENT) {
                    depth++;
                    if (++elements > MAX_ELEMENTS || depth > MAX_DEPTH) throw new XMLStreamException("XML limit exceeded");
                    String local = reader.getLocalName();
                    if ("Title".equals(local) && controlTitle == null) { controlTitle = reader.getElementText().trim(); depth--; }
                    else if ("EventID".equals(local) && eventId == null) { eventId = reader.getElementText().trim(); depth--; }
                    else if ("Serial".equals(local) && serial == null) { serial = reader.getElementText().trim(); depth--; }
                    else if ("ReportDateTime".equals(local) && reportDateTime == null) { reportDateTime = reader.getElementText().trim(); depth--; }
                    else if ("InfoType".equals(local) && infoType == null) { infoType = reader.getElementText().trim(); depth--; }
                } else if (type == XMLStreamConstants.END_ELEMENT) depth--;
                else if (type == XMLStreamConstants.DTD || type == XMLStreamConstants.ENTITY_REFERENCE)
                    throw new XMLStreamException("DTD and entities are forbidden");
            }
            reader.close();
            return new BulletinMetadata(controlTitle, eventId, serial, reportDateTime, infoType);
        } catch (XMLStreamException e) {
            throw new IllegalArgumentException("Unsafe or invalid XML", e);
        }
    }

    private static XMLInputFactory factory() {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
        factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);
        factory.setXMLResolver((publicID, systemID, baseURI, namespace) -> {
            throw new XMLStreamException("External resolution is forbidden");
        });
        return factory;
    }

    public record AtomEntry(String id, String href, String updated) {}
    public record BulletinMetadata(String controlTitle, String eventId, String serial,
                                   String reportDateTime, String infoType) {}
}
