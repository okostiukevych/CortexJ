package io.cortexj.research;

import java.util.Locale;

/**
 * Renders {@link Cards.Citation}, {@link Cards.ModelCard}, and
 * {@link Cards.DatasetCard} into publication-ready BibTeX and Markdown (#226).
 */
public final class BibTeXRenderer {

    private BibTeXRenderer() {
    }

    public static String toBibTeX(String citeKey, Cards.Citation citation) {
        if (citation == null) {
            throw new IllegalArgumentException("citation must not be null");
        }
        String key = (citeKey == null || citeKey.trim().isEmpty())
                ? "cortexj" + (citation.year() > 0 ? citation.year() : "")
                : citeKey.trim().replaceAll("[^A-Za-z0-9_-]", "");
        StringBuilder bib = new StringBuilder();
        bib.append("@misc{").append(key).append(",\n");
        if (!citation.authors().isEmpty()) {
            bib.append("  author = {").append(String.join(" and ", citation.authors())).append("},\n");
        }
        bib.append("  title = {{").append(citation.title()).append("}},\n");
        if (citation.year() > 0) {
            bib.append("  year = {").append(citation.year()).append("},\n");
        }
        if (!citation.venue().isEmpty()) {
            bib.append("  howpublished = {").append(citation.venue()).append("},\n");
        }
        if (!citation.identifier().isEmpty()) {
            String field = citation.identifier().toLowerCase(Locale.ROOT).startsWith("10.") ? "doi" : "note";
            bib.append("  ").append(field).append(" = {").append(citation.identifier()).append("},\n");
        }
        bib.append("}\n");
        return bib.toString();
    }

    public static String toMarkdown(Cards.ModelCard card) {
        if (card == null) {
            throw new IllegalArgumentException("card must not be null");
        }
        StringBuilder md = new StringBuilder();
        md.append("# Model Card: ").append(card.identity().id()).append("\n\n");
        md.append("- **Intended Use:** ").append(card.intendedUse()).append('\n');
        md.append("- **Limitations:** ").append(card.limitations()).append('\n');
        md.append("- **License:** ").append(card.license()).append('\n');
        if (card.citation() != null) {
            md.append("\n## Citation\n\n```bibtex\n")
                    .append(toBibTeX(card.identity().id(), card.citation()))
                    .append("```\n");
        }
        return md.toString();
    }

    public static String toMarkdown(Cards.DatasetCard card) {
        if (card == null) {
            throw new IllegalArgumentException("card must not be null");
        }
        StringBuilder md = new StringBuilder();
        md.append("# Dataset Card\n\n");
        md.append("- **Fingerprint:** `").append(card.fingerprint()).append("`\n");
        md.append("- **Source:** ").append(card.source()).append('\n');
        md.append("- **Rows:** ").append(card.rows()).append('\n');
        md.append("- **License:** ").append(card.license()).append('\n');
        if (card.citation() != null) {
            md.append("\n## Citation\n\n```bibtex\n")
                    .append(toBibTeX("dataset", card.citation()))
                    .append("```\n");
        }
        return md.toString();
    }
}
