package com.lcq.aiagent.kb.rag;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Identities, relationships and aliases are supplied by the published document versions. */
final class ProductCatalog {
    record Header(UUID task, String text, String title) {}
    record Product(String id, UUID task) {}
    record Chapter(UUID task, String section) {}
    record Match(Map<UUID, Product> tasks, List<Product> products, String remainder,
                 Map<UUID, List<Product>> shared, Map<String, List<String>> relatedTasks) {
        Set<UUID> allTasks() {
            var all = new LinkedHashSet<>(tasks.keySet());
            all.addAll(shared.keySet());
            return all;
        }
    }

    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}]+");
    private final Map<String, Product> products = new LinkedHashMap<>();
    private final Map<UUID, String> owners = new LinkedHashMap<>();
    private final Map<UUID, List<String>> shared = new LinkedHashMap<>();
    private final Map<String, Map<String, List<String>>> sections = new HashMap<>();
    private final ProductNames names;

    ProductCatalog(List<Header> headers) {
        this(headers, ignored -> List.of());
    }

    ProductCatalog(List<Header> headers, java.util.function.Function<Set<UUID>, List<Chapter>> loadChapters) {
        var entries = new ArrayList<ProductNames.Entry>();
        var yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        for (var header : headers) {
            var metadata = identityFields(header.text, yaml);
            if ("product".equals(metadata.get("doc_type")) && metadata.get("id") instanceof String id && !id.isBlank()) {
                owners.put(header.task, id);
                products.putIfAbsent(id, new Product(id, header.task));
                var aliases = new LinkedHashSet<String>();
                var brands = new LinkedHashSet<String>();
                aliases.add(normalize(id));
                if (metadata.get("brand_id") instanceof String brand && !brand.isBlank()) brands.add(normalize(brand));
                if (header.title != null) {
                    var title = header.title.split("[|｜]", 2);
                    if (title.length == 2 && !title[0].isBlank()) brands.add(normalize(title[0]));
                    aliases.add(normalize(title[title.length - 1]));
                }
                if (metadata.get("aliases") instanceof List<?> declared) {
                    for (Object alias : declared) if (alias instanceof String text) aliases.add(normalize(text));
                }
                brands.remove("");
                entries.add(new ProductNames.Entry(id, aliases, brands));
            } else if (metadata.get("product_id") instanceof String id) {
                owners.put(header.task, id);
            } else if (metadata.get("product_ids") instanceof List<?> ids) {
                shared.put(header.task, ids.stream().filter(String.class::isInstance).map(String.class::cast).toList());
            }
        }
        names = new ProductNames(entries);
        if (!shared.isEmpty()) {
            for (var chapter : loadChapters.apply(shared.keySet())) {
                names.headingOwner(chapter.section(), shared.getOrDefault(chapter.task(), List.of())).ifPresent(id ->
                        sections.computeIfAbsent(id, ignored -> new LinkedHashMap<>())
                                .computeIfAbsent(chapter.task().toString(), ignored -> new ArrayList<>()).add(chapter.section()));
            }
        }
    }

    private static final Set<String> IDENTITY_FIELDS = Set.of("id", "doc_type", "brand_id", "aliases",
            "product_id", "product_ids");
    private static final Pattern FIELD = Pattern.compile("([A-Za-z_][A-Za-z_0-9-]*):(?:\\s|$).*");

    /** Parse fields independently: an unrelated long value or a malformed optional list cannot hide a valid id. */
    private static Map<String, Object> identityFields(String header, Yaml yaml) {
        var fields = new HashMap<String, Object>();
        var value = new StringBuilder();
        String key = null;
        int rootIndent = -1;
        for (String line : header.lines().toList()) {
            String stripped = line.stripLeading();
            int indent = line.length() - stripped.length();
            var field = FIELD.matcher(stripped);
            if ((rootIndent < 0 || indent == rootIndent) && field.matches()) {
                readField(key, value, yaml, fields);
                rootIndent = indent;
                key = field.group(1);
                value.setLength(0);
            }
            if (key != null && IDENTITY_FIELDS.contains(key)) value.append(line).append('\n');
        }
        readField(key, value, yaml, fields);
        return fields;
    }

    private static void readField(String key, StringBuilder value, Yaml yaml, Map<String, Object> fields) {
        if (value.isEmpty()) return;
        try {
            if (yaml.load(value.toString()) instanceof Map<?, ?> parsed) fields.put(key, parsed.get(key));
        } catch (YAMLException ignored) {
            // Continue with independently readable fields and the ordinary vector fallback.
        }
    }

    record BrandScope(Set<UUID> included, Set<UUID> excluded, Set<String> labels) {}

    BrandScope brandScope(String text) {
        var products = names.productsWithBrand(text);
        var included = new LinkedHashSet<UUID>();
        var excluded = new LinkedHashSet<UUID>();
        if (!products.isEmpty()) owners.forEach((task, id) -> {
            if (products.contains(id)) included.add(task);
            else if (this.products.containsKey(id)) excluded.add(task);
        });
        return new BrandScope(included, excluded, names.brandLabels(products));
    }

    Map<String, List<String>> relatedSections(String productId) {
        return sections.getOrDefault(productId, Map.of());
    }

    static String normalize(String text) {
        return SEPARATORS.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)).replaceAll(" ").strip();
    }

    Match match(String text) {
        var resolved = names.resolve(text);
        var ids = new LinkedHashSet<>(resolved.ids());
        var tasks = new LinkedHashMap<UUID, Product>();
        var related = new LinkedHashMap<String, List<String>>();
        var sharedTasks = new LinkedHashMap<UUID, List<Product>>();
        if (!ids.isEmpty()) {
            owners.forEach((task, id) -> {
                if (ids.contains(id)) {
                    tasks.put(task, products.get(id));
                    related.computeIfAbsent(id, ignored -> new ArrayList<>()).add(task.toString());
                }
            });
            shared.forEach((task, references) -> {
                var common = references.stream().filter(ids::contains).map(products::get).toList();
                if (!common.isEmpty()) sharedTasks.put(task, common);
            });
        }
        return new Match(tasks, ids.stream().map(products::get).toList(), resolved.remainder(), sharedTasks, related);
    }

    /** A chapter/paragraph can explicitly cite another product even when its file has no typed relationships. */
    List<Product> mentionedIn(UUID task, String text, Match match) {
        if (owners.containsKey(task)) return List.of(); // A different product's dossier remains evidence for its owner.
        var mentions = names.exactMentions(text);
        if (!mentions.isEmpty()) return match.products.stream().filter(p -> mentions.contains(p.id)).toList();
        // A guide can discuss an entire group without repeating every product name in every paragraph.
        return match.shared.getOrDefault(task, List.of());
    }
}
