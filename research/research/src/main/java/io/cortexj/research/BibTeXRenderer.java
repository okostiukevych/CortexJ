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
        if (key.isEmpty()) {
            key = "cortexj";
        }
        StringBuilder bib = new StringBuilder();
        bib.append("@misc{").append(key).append(",\n");
        if (!citation.authors().isEmpty()) {
            bib.append("  author = {").append(citation.authors().stream().map(BibTeXRenderer::tex).collect(java.util.stream.Collectors.joining(" and "))).append("},\n");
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

    public static String toMarkdown(Cards.ModelCard card) {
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
        }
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
                    .append(toBibTeX("dataset", card.citation()))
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
