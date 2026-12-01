package com.lcq.aiagent.kb.rag;

import org.springframework.ai.document.Document;

import java.util.*;
import java.util.regex.Pattern;

/** Rank fusion over the vector candidates. No labeled examples or domain vocabulary are required. */
final class EvidenceRanking {
    private static final Pattern TOKEN = Pattern.compile("\\p{IsHan}+|[\\p{L}&&[^\\p{IsHan}]]+|\\p{Nd}+");
    private static final Pattern URL = Pattern.compile("https?://[^\\s)\\]]+");
    private static final double K1 = 1.2;
    private static final double B = 0.75;
    private static final int RRF_K = 60;

    private EvidenceRanking() {}

    static List<Document> fuse(String terms, List<Document> dense) {
        return fuse(terms, dense, Map.of());
    }

    static List<Document> fuse(String terms, List<Document> dense, Map<String, Double> identifierVotes) {
        if (dense.size() < 2) return dense;
        var wanted = frequencies(terms).keySet();
        if (wanted.isEmpty() && identifierVotes.isEmpty()) return dense;

        var documents = new ArrayList<Map<String, Integer>>();
        var lengths = new int[dense.size()];
        var documentFrequency = new HashMap<String, Integer>();
        for (int i = 0; i < dense.size(); i++) {
            var hit = dense.get(i);
            String section = (String) hit.getMetadata().get("section");
            var counts = frequencies(section + "\n" + URL.matcher(hit.getText()).replaceAll(" "));
            lengths[i] = counts.values().stream().mapToInt(Integer::intValue).sum();
            counts.keySet().retainAll(wanted);
            counts.keySet().forEach(term -> documentFrequency.merge(term, 1, Integer::sum));
            documents.add(counts);
        }
        if (documentFrequency.isEmpty() && identifierVotes.isEmpty()) return dense;
        double average = Arrays.stream(lengths).average().orElse(1);
        int n = dense.size();
        var lexical = new double[n];
        var order = new ArrayList<Integer>(n);
        for (int i = 0; i < n; i++) {
            order.add(i);
            double normalization = K1 * (1 - B + B * lengths[i] / average);
            for (var entry : documents.get(i).entrySet()) {
                int df = documentFrequency.get(entry.getKey());
                double idf = Math.log1p((n - df + 0.5) / (df + 0.5));
                int tf = entry.getValue();
                lexical[i] += idf * tf * (K1 + 1) / (tf + normalization);
            }
        }
        order.sort(Comparator.comparingDouble((Integer i) -> lexical[i]).reversed());
        var fused = new double[n];
        int tiedRank = 1;
        for (int position = 0; position < n; position++) {
            int i = order.get(position);
            if (position > 0 && lexical[i] != lexical[order.get(position - 1)]) tiedRank = position + 1;
            fused[i] = 1.0 / (RRF_K + i + 1) + identifierVotes.getOrDefault(dense.get(i).getId(), 0.0);
            if (lexical[i] > 0) fused[i] += 1.0 / (RRF_K + tiedRank);
        }
        order.sort(Comparator.comparingDouble((Integer i) -> fused[i]).reversed().thenComparingInt(i -> i));
        return order.stream().map(dense::get).toList();
    }

    static double rankVote(int position, double reliability) {
        return reliability / (RRF_K + position);
    }

    static Map<String, Integer> frequencies(String text) {
        var counts = new HashMap<String, Integer>();
        var tokens = TOKEN.matcher(ProductCatalog.normalize(text));
        while (tokens.find()) {
            String word = tokens.group();
            if (Character.UnicodeScript.of(word.codePointAt(0)) == Character.UnicodeScript.HAN
                    && word.codePointCount(0, word.length()) > 1) {
                int[] codes = word.codePoints().toArray();
                for (int i = 0; i < codes.length - 1; i++) counts.merge(new String(codes, i, 2), 1, Integer::sum);
            } else {
                counts.merge(word, 1, Integer::sum);
            }
        }
        return counts;
    }
}
