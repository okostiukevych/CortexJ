package io.cortexj.research;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Renders {@link Cards.Citation}, {@link Cards.ModelCard}, and
 * {@link Cards.DatasetCard} into publication-ready BibTeX and Markdown (#226).
 */
public final class BibTeXRenderer {

    private BibTeXRenderer() {
    }

    public static String toBibTeX(String citeKey, Cards.Citation citation) {
        return bib(citeKey, citation, false);
    }

    static String bib(String citeKey, Cards.Citation citation, boolean legacy) {
        if (citation == null || (!legacy && citation.authors().stream().anyMatch(String::isBlank))) {
            throw new IllegalArgumentException("citation and nonblank author names are required");
        }
        String key = (citeKey == null || citeKey.trim().isEmpty())
                ? "cortexj" + (citation.year() > 0 ? citation.year() : "")
                : citeKey.trim().replaceAll("[^A-Za-z0-9_-]", "");
        if (key.isEmpty()) {
            key = "cortexj";
        }
        StringBuilder bib = new StringBuilder();
        bib.append("@misc{").append(key).append(",\n");
        if (!citation.authors().isEmpty()) {
            bib.append("  author = {").append(citation.authors().stream()
                    .map(author -> !legacy && (author.matches("(?is).*\\band\\b.*") || author.contains(","))
                            ? "{" + tex(author) + "}" : tex(author))
                    .collect(java.util.stream.Collectors.joining(" and "))).append("},\n");
        }
        bib.append("  title = {{").append(tex(citation.title())).append("}},\n");
        if (citation.year() > 0) {
            bib.append("  year = {").append(citation.year()).append("},\n");
        }
        if (!citation.venue().isEmpty()) {
            bib.append("  howpublished = {").append(tex(citation.venue())).append("},\n");
        }
        if (!citation.identifier().isEmpty()) {
            String field = citation.identifier().toLowerCase(Locale.ROOT).startsWith("10.") ? "doi" : "note";
            bib.append("  ").append(field).append(" = {").append(tex(citation.identifier())).append("},\n");
        }
        bib.append("}\n");
        return bib.toString();
    }

    /** CSL literals preserve author boundaries without guessing personal name components. */
    public static byte[] toCslJson(String citeKey, Cards.Citation citation) throws IOException {
        if (citation == null || citeKey == null || citeKey.isBlank()
                || citation.authors().stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("citation and id are required");
        }
        Map<String, Object> item = new TreeMap<>();
        item.put("id", citeKey);
        item.put("type", "document");
        item.put("title", citation.title());
        if (!citation.authors().isEmpty()) {
            item.put("author", citation.authors().stream().map(name -> Map.of("literal", name)).toList());
        }
        if (citation.year() > 0) {
            item.put("issued", Map.of("date-parts", List.of(List.of(citation.year()))));
        }
        if (!citation.venue().isEmpty()) {
            item.put("container-title", citation.venue());
        }
        if (!citation.identifier().isEmpty()) {
            item.put(citation.identifier().startsWith("10.") ? "DOI" : "note", citation.identifier());
        }
        return CardJson.encode(item);
    }

    public static String toMarkdown(Cards.ExperimentCard card) {
        StringBuilder md = new StringBuilder("# Experiment Card\n\n");
        md.append("- **Run:** ").append(markdown(card.link().runId())).append('\n');
        md.append("- **Model:** ").append(markdown(card.modelId())).append('\n');
        md.append("- **Revision:** ").append(markdown(card.link().revision())).append('\n');
        md.append("- **Dataset:** ").append(markdown(card.link().datasetFingerprint())).append('\n');
        md.append("- **Backend:** ").append(markdown(card.backend())).append('\n');
        new TreeMap<>(card.metrics()).forEach((key, value) ->
                md.append("- **").append(markdown(key)).append(":** ").append(markdown(value)).append('\n'));
        return md.toString();
    }

    public static String toMarkdown(Cards.ModelCard card) {
        return markdown(card, false);
    }

    static String markdown(Cards.ModelCard card, boolean legacy) {
        if (card == null) {
            throw new IllegalArgumentException("card must not be null");
        }
        StringBuilder md = new StringBuilder();
        md.append("# Model Card: ").append(markdown(card.identity().id())).append("\n\n");
        md.append("- **Intended Use:** ").append(markdown(card.intendedUse())).append('\n');
        md.append("- **Limitations:** ").append(markdown(card.limitations())).append('\n');
        md.append("- **License:** ").append(markdown(card.license())).append('\n');
        if (card.link() != null) {
            md.append("- **Run:** ").append(markdown(card.link().runId())).append('\n');
            md.append("- **Revision:** ").append(markdown(card.link().revision())).append('\n');
        } else if (card.identity().revision() != null) {
            md.append("- **Revision:** ").append(markdown(card.identity().revision())).append('\n');
        }
        if (card.citation() != null) {
            md.append("\n## Citation\n\n```bibtex\n")
                    .append(bib(card.identity().id(), card.citation(), legacy))
                    .append("```\n");
        }
        return md.toString();
    }

    public static String toMarkdown(Cards.DatasetCard card) {
        return markdown(card, false);
    }

    static String markdown(Cards.DatasetCard card, boolean legacy) {
        if (card == null) {
            throw new IllegalArgumentException("card must not be null");
        }
        StringBuilder md = new StringBuilder();
        md.append("# Dataset Card\n\n");
        md.append("- **Fingerprint:** `").append(markdown(card.fingerprint())).append("`\n");
        md.append("- **Source:** ").append(markdown(card.source())).append('\n');
        md.append("- **Rows:** ").append(card.rows()).append('\n');
        md.append("- **License:** ").append(markdown(card.license())).append('\n');
        if (card.link() != null) {
            md.append("- **Run:** ").append(markdown(card.link().runId())).append('\n');
            md.append("- **Revision:** ").append(markdown(card.link().revision())).append('\n');
        }
        if (card.citation() != null) {
            md.append("\n## Citation\n\n```bibtex\n")
                    .append(bib("dataset", card.citation(), legacy))
                    .append("```\n");
        }
        return md.toString();
    }

    private static String tex(String text) {
        StringBuilder out = new StringBuilder();
        for (char c : text.toCharArray()) {
            switch (c) {
                case '\\' -> out.append("\\textbackslash{}");
                case '^' -> out.append("\\textasciicircum{}");
                case '~' -> out.append("\\textasciitilde{}");
                case '{', '}', '#', '%', '$', '_', '&' -> out.append('\\').append(c);
                default -> out.append(Character.isISOControl(c) ? ' ' : c);
            }
        }
        return out.toString();
    }

    private static String markdown(String value) {
        StringBuilder out = new StringBuilder();
        for (char c : value.toCharArray()) {
            if ("\\![]()*_<>|~".indexOf(c) >= 0) {
                out.append('\\');
            }
            if (c == 96) {
                out.append("&#96;");
            } else {
                out.append(Character.isISOControl(c) ? ' ' : c);
            }
        }
        return out.toString();
    }
}
