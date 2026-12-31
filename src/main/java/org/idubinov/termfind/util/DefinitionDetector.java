package org.idubinov.termfind.util;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class DefinitionDetector {

    public record DefinitionCandidate(String term, String definition, int pageNumber) {
    }

    private static final String DEFINITION_CUE = "это|называется|называют|представляет собой";
    private static final Pattern CUE_PATTERN = Pattern.compile(DEFINITION_CUE, Pattern.CASE_INSENSITIVE);

    private static final Pattern DEFINITION_PATTERN = Pattern.compile(
            "([А-Яа-яЁёA-Za-z][А-Яа-яЁёA-Za-z0-9 \\\\-]{2,60}?)" +
                    "\\s*(?:—|–)?\\s*" +
                    "(?:" + DEFINITION_CUE + ")" +
                    "[\\s:—\\-]+" +
                    "([^.;]{10,400})",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern SENTENCE_TRIM = Pattern.compile("^\\s+|[\\s.,;:–—-]+$");

    public List<DefinitionCandidate> detect(String pageText, int pageNumber) {
        String cleaned = TextCleaner.clean(pageText);
        if (!CUE_PATTERN.matcher(cleaned).find()) return List.of();

        List<DefinitionCandidate> candidates = new ArrayList<>();
        Matcher matcher = DEFINITION_PATTERN.matcher(cleaned);

        while (matcher.find()) {
            String term = SENTENCE_TRIM.matcher(matcher.group(1)).replaceAll("");

            String definition = matcher.group(2).trim();

            if (!term.isEmpty() && !definition.isEmpty()) {
                candidates.add(new DefinitionCandidate(term, definition, pageNumber));
            }
        }
        return candidates;
    }

    public List<DefinitionCandidate> detectForTerm(String pageText, int pageNumber, String searchTerm){
        List<DefinitionCandidate> all = detect(pageText, pageNumber);
        return all.stream()
                .filter(c -> c.term().toLowerCase().contains(searchTerm.toLowerCase()))
                .toList();
    }
}
