package io.cortexj.research;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class CitationContractTest {
    @Test
    void citationsRoundTrip() throws Exception {
        var source = new Cards.Citation(List.of("Renée", "Research and Data", "Li, M."),
                "A & B_{λ} 50%", 2026, "AI #1", "10.1234/a_b");
        String bib = BibTeXRenderer.toBibTeX("demo", source);
        assertEquals(bib, BibTeXRenderer.toBibTeX("demo", source));
        Map<String, String> fields = parseMisc(bib);
        assertEquals(source.authors(), splitAuthors(fields.get("author")));
        assertEquals(source.title(), unescape(fields.get("title")));
        assertEquals(source.year(), Integer.parseInt(fields.get("year")));
        assertEquals(source.venue(), unescape(fields.get("howpublished")));
        assertEquals(source.identifier(), unescape(fields.get("doi")));

        byte[] csl = BibTeXRenderer.toCslJson("demo", source);
        assertArrayEquals(csl, BibTeXRenderer.toCslJson("demo", source));
        var item = new ObjectMapper().readTree(csl);
        assertEquals("demo", item.required("id").textValue());
        assertEquals("document", item.required("type").textValue());
        assertEquals(source.title(), item.required("title").textValue());
        assertEquals(source.venue(), item.required("container-title").textValue());
        assertEquals(source.identifier(), item.required("DOI").textValue());
        assertEquals(source.year(), item.at("/issued/date-parts/0/0").intValue());
        assertEquals(source.authors().size(), item.required("author").size());
        for (int i = 0; i < source.authors().size(); i++) {
            assertEquals(source.authors().get(i), item.at("/author/" + i + "/literal").textValue());
        }
        var minimal = new Cards.Citation(null, "Δ", 0, "", "");
        assertEquals("{\"id\":\"demo\",\"title\":\"Δ\",\"type\":\"document\"}",
                new String(BibTeXRenderer.toCslJson("demo", minimal), UTF_8));
        assertEquals(Map.of("title", "{Δ}"), parseMisc(BibTeXRenderer.toBibTeX("demo", minimal)));
        assertThrows(IllegalArgumentException.class, () -> BibTeXRenderer.toCslJson("", source));
        var invalid = new Cards.Citation(List.of(" "), "Draft", 0, "", "");
        assertThrows(IllegalArgumentException.class, () -> BibTeXRenderer.toCslJson("demo", invalid));
        assertThrows(IllegalArgumentException.class, () -> BibTeXRenderer.toBibTeX("demo", invalid));
    }

    // Independent reader for the emitted braced @misc subset. Never split inside a group.
    private static Map<String, String> parseMisc(String input) {
        var fields = new HashMap<String, String>();
        var lines = input.lines().toList();
        assertEquals("@misc{demo,", lines.getFirst());
        assertEquals("}", lines.getLast());
        for (String line : lines.subList(1, lines.size() - 1)) {
            int delimiter = line.indexOf(" = {");
            assertTrue(delimiter > 0 && line.endsWith("},"));
            String value = line.substring(delimiter + 4, line.length() - 2);
            assertNull(fields.put(line.substring(0, delimiter).trim(), value));
        }
        return fields;
    }

    private static List<String> splitAuthors(String value) {
        var names = new ArrayList<String>();
        int start = 0;
        int depth = 0;
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) == '\\') {
                i++;
            } else if (value.charAt(i) == '{') {
                depth++;
            } else if (value.charAt(i) == '}') {
                assertTrue(--depth >= 0);
            } else if (depth == 0 && value.startsWith(" and ", i)) {
                names.add(unescape(value.substring(start, i)));
                start = i + 5;
                i += 4;
            }
        }
        assertEquals(0, depth);
        names.add(unescape(value.substring(start)));
        return names;
    }

    private static String unescape(String value) {
        String raw = value.startsWith("{") && value.endsWith("}") ? value.substring(1, value.length() - 1) : value;
        return raw.replaceAll("\\\\([{}#%$_&])", "$1");
    }
}
