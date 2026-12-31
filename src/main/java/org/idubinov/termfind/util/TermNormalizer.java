package org.idubinov.termfind.util;

import org.tartarus.snowball.ext.russianStemmer;

import java.util.Locale;
import java.util.regex.Pattern;

public class TermNormalizer {

    private static final ThreadLocal<russianStemmer> STEMMER = ThreadLocal.withInitial(russianStemmer::new);
    private static final Pattern EDGES = Pattern.compile("^[^а-яa-z0-9]+|[^а-яa-z0-9]+$");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    public static String normalize(String text){
        if (text == null || text.isBlank()) return "";

        String[] words = WHITESPACE.split(text.toLowerCase(Locale.ROOT).trim());
        StringBuilder result = new StringBuilder();

        russianStemmer stemmer = STEMMER.get();
        for (String word : words) {
            if (word.length() <= 2){
                result.append(word).append(" ");
                continue;
            }

            word = EDGES.matcher(word).replaceAll("");

            if (!word.isEmpty()){
                stemmer.setCurrent(word);
                if (stemmer.stem()){
                    result.append(stemmer.getCurrent()).append(" ");
                } else {
                    result.append(word).append(" ");
                }
            }
        }

        return result.toString().trim();
    }

    public static boolean containsNormalized(String text, String searchTerm) {
        String normalizedText = normalize(text);
        String normalizedSearch = normalize(searchTerm);
        return normalizedText.contains(normalizedSearch);
    }
}