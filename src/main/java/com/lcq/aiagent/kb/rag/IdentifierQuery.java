package com.lcq.aiagent.kb.rag;

import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Whole identifiers, including their letters, decimal points and hyphens, independent of the embedding. */
record IdentifierQuery(List<String> patterns, Set<String> contextTerms) {
    private static final Pattern TOKEN = Pattern.compile("[a-z0-9]+(?:[.\\-][a-z0-9]+)*");
    private static final Pattern DIGIT = Pattern.compile("[0-9]");
    private static final Pattern FOLLOWING_WORD = Pattern.compile("\\s+([a-z]+)(?![a-z0-9])");
    static final String SEPARATOR = "\u001f";

    static IdentifierQuery parse(String text) {
        String folded = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        var residual = new StringBuilder(folded);
        var codes = new LinkedHashSet<String>();
        var tokens = TOKEN.matcher(folded);
        while (tokens.find()) {
            String token = tokens.group();
            if (!DIGIT.matcher(token).find()) continue;
            if (token.length() <= 64 && codes.size() < 32) {
                // A bare integer must not match part of a decimal or a longer alphanumeric model number.
                String exact = token.replace(".", "[.]").replaceAll("(?<=[0-9])(?=[a-z])|(?<=[a-z])(?=[0-9])", "[[:space:]]*");
                var suffix = FOLLOWING_WORD.matcher(folded).region(tokens.end(), folded.length());
                if (Character.isDigit(token.charAt(token.length() - 1)) && suffix.lookingAt()) {
                    exact += "([[:space:]]*" + suffix.group(1) + ")?";
                }
                codes.add("(?<![a-z0-9])(?<![0-9][.])" + exact + "(?![a-z0-9])(?![.][0-9])");
            }
            for (int i = tokens.start(); i < tokens.end(); i++) residual.setCharAt(i, ' ');
        }
        return new IdentifierQuery(List.copyOf(codes), EvidenceRanking.frequencies(residual.toString()).keySet());
    }
}
