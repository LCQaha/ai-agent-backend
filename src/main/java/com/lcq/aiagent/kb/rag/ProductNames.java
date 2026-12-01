package com.lcq.aiagent.kb.rag;

import java.util.*;
import java.util.stream.Collectors;

/** Resolves catalog names using longest exact spans, then IDF-weighted partial name coverage. */
final class ProductNames {
    record Entry(String id, Set<String> names, Set<String> brands) {}
    record Resolution(List<String> ids, String remainder) {}
    private record Mention(int start, int end, String id) {}
    private record Signature(String id, Set<String> terms, double weight) {}
    private record Partial(String id, Set<String> matched, double score) {}

    private final Map<String, Set<String>> exact = new LinkedHashMap<>();
    private final Map<String, Set<String>> brands = new HashMap<>();
    private final Map<String, Set<String>> sectionNames = new HashMap<>();
    private final Map<String, Set<String>> productTerms = new HashMap<>();
    private final List<Signature> signatures = new ArrayList<>();
    private final Map<String, Integer> df = new HashMap<>();
    private final int size;

    ProductNames(List<Entry> entries) {
        var byProduct = new LinkedHashMap<String, Set<Set<String>>>();
        for (var entry : entries) {
            var termsByName = byProduct.computeIfAbsent(entry.id, ignored -> new LinkedHashSet<>());
            var qualifiers = brands.computeIfAbsent(entry.id, ignored -> new LinkedHashSet<>());
            qualifiers.addAll(entry.brands);
            for (var name : entry.names) {
                if (name.length() < 2) continue;
                exact.computeIfAbsent(name, ignored -> new LinkedHashSet<>()).add(entry.id);
                String unbranded = name;
                for (String brand : entry.brands) unbranded = unbranded.replace(brand, " ");
                var headings = sectionNames.computeIfAbsent(entry.id, ignored -> new HashSet<>());
                headings.add(name);
                String shortName = ProductCatalog.normalize(unbranded);
                if (shortName.length() >= 2) headings.add(shortName);
                var terms = EvidenceRanking.frequencies(unbranded).keySet();
                productTerms.computeIfAbsent(entry.id, ignored -> new HashSet<>()).addAll(terms);
                if (terms.size() > 1) termsByName.add(terms);
            }
        }
        size = byProduct.size();
        byProduct.values().forEach(names -> names.stream().flatMap(Set::stream).distinct()
                .forEach(term -> df.merge(term, 1, Integer::sum)));
        byProduct.forEach((id, names) -> names.forEach(terms ->
                signatures.add(new Signature(id, terms, weight(terms)))));
    }

    Set<String> productsWithBrand(String text) {
        String normalized = ProductCatalog.normalize(text);
        var matches = new HashSet<String>();
        brands.forEach((id, labels) -> {
            if (labels.stream().anyMatch(label -> containsName(normalized, label))) matches.add(id);
        });
        return matches;
    }

    Set<String> brandLabels(Set<String> products) {
        return products.stream().flatMap(id -> brands.getOrDefault(id, Set.of()).stream()).collect(Collectors.toSet());
    }

    List<String> exactMentions(String text) {
        return exactMatches(ProductCatalog.normalize(text)).stream().map(Mention::id).distinct().toList();
    }

    /** A dedicated heading names the product itself; scenario/overview headings stay shared. */
    Optional<String> headingOwner(String section, List<String> referenced) {
        String[] levels = section.split(" / ");
        String heading = ProductCatalog.normalize(levels[levels.length - 1]);
        var matches = referenced.stream().filter(id -> sectionNames.getOrDefault(id, Set.of()).contains(heading))
                .distinct().toList();
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    Resolution resolve(String text) {
        String question = ProductCatalog.normalize(text);
        var mentions = exactMatches(question);
        var selected = new LinkedHashSet<String>();
        var remainder = question.toCharArray();
        for (var mention : mentions) {
            selected.add(mention.id);
            Arrays.fill(remainder, mention.start, mention.end, ' ');
        }

        String residual = new String(remainder);
        var queryTerms = EvidenceRanking.frequencies(question).keySet();
        var newTerms = new HashSet<>(EvidenceRanking.frequencies(residual).keySet());
        for (var id : selected) newTerms.removeAll(productTerms.getOrDefault(id, Set.of()));
        var partials = new ArrayList<Partial>();
        for (var signature : signatures) {
            if (selected.contains(signature.id)) continue;
            var shared = signature.terms.stream().filter(queryTerms::contains).collect(Collectors.toSet());
            if (shared.size() < 2 || shared.stream().noneMatch(term -> df.get(term) <= Math.sqrt(size))) continue;
            // A shared family/brand may occur only once in a comparison. Reuse it only if the
            // remaining words also distinguish this candidate from the product already identified.
            if (!selected.isEmpty() && shared.stream().noneMatch(newTerms::contains)) continue;

            double support = weight(shared);
            double coverage = support / signature.weight;
            // With a separately matched brand we can tolerate roughly half of the name being omitted.
            boolean brandMatch = brands.get(signature.id).stream().anyMatch(brand -> containsName(question, brand));
            if (coverage < (brandMatch ? 0.5 : 2.0 / 3.0)) continue;
            partials.add(new Partial(signature.id, shared, support * coverage));
        }
        partials.sort(Comparator.comparingDouble(Partial::score).reversed());
        var leaders = new ArrayList<Partial>();
        for (var partial : partials) {
            // A weaker candidate explaining only terms already explained by a stronger name is redundant.
            // Ties remain ambiguous; disjoint sets of name terms can refer to different products.
            if (leaders.stream().anyMatch(prior -> prior.score > partial.score
                    && prior.matched.containsAll(partial.matched))) continue;
            if (selected.add(partial.id)) leaders.add(partial);
        }
        return new Resolution(List.copyOf(selected), residual);
    }

    private double weight(Set<String> terms) {
        return terms.stream().mapToDouble(term -> Math.log1p((size - df.get(term) + 0.5) / (df.get(term) + 0.5))).sum();
    }

    private List<Mention> exactMatches(String question) {
        var mentions = new ArrayList<Mention>();
        exact.forEach((name, ids) -> {
            for (int start = question.indexOf(name); start >= 0; start = question.indexOf(name, start + 1)) {
                int end = start + name.length();
                if (!bounded(question, start, end)) continue;
                var qualified = ids.size() < 2 ? List.<String>of() : ids.stream()
                        .filter(id -> brands.get(id).stream().anyMatch(brand -> containsName(question, brand))).toList();
                for (var id : qualified.isEmpty() ? ids : qualified) mentions.add(new Mention(start, end, id));
            }
        });
        mentions.sort(Comparator.comparingInt(Mention::start)
                .thenComparing(Comparator.comparingInt(Mention::end).reversed()));
        var selected = new ArrayList<Mention>();
        int lastStart = -1, lastEnd = -1;
        for (var mention : mentions) {
            if (mention.start < lastEnd && !(mention.start == lastStart && mention.end == lastEnd)) continue;
            selected.add(mention);
            lastStart = mention.start;
            lastEnd = mention.end;
        }
        return selected;
    }

    private static boolean containsName(String text, String name) {
        for (int pos = text.indexOf(name); pos >= 0; pos = text.indexOf(name, pos + 1)) {
            if (bounded(text, pos, pos + name.length())) return true;
        }
        return false;
    }

    private static boolean bounded(String text, int start, int end) {
        return (start == 0 || !sameLatinWord(text.charAt(start - 1), text.charAt(start)))
                && (end == text.length() || !sameLatinWord(text.charAt(end - 1), text.charAt(end)));
    }

    private static boolean sameLatinWord(char a, char b) {
        return a < 128 && b < 128 && Character.isLetterOrDigit(a) && Character.isLetterOrDigit(b);
    }
}
