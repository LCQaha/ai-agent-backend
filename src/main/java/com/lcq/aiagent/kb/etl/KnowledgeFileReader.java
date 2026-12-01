package com.lcq.aiagent.kb.etl;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads one version of an object. Locations always refer to physical lines in that object. */
@Component
public final class KnowledgeFileReader {
    public static final Set<String> SUPPORTED_EXTENSIONS = Set.of("md", "markdown", "txt", "jsonl");
    /** A sanitized error the index worker can display to the uploader. */
    public static final class FileFormatException extends IOException {
        private FileFormatException(String message) { super(message); }
    }

    public record Chunk(String text, String section, int lineStart, int lineEnd) {}
    private static final int CHUNK_LENGTH = 1000;
    private static final int MAX_LINE_LENGTH = 256 * 1024;
    private static final Pattern HEADING = Pattern.compile("^ {0,3}(#{1,6})[ \\t]+(.+)$");
    private static final Pattern YAML_FIELD = Pattern.compile("[A-Za-z_][A-Za-z_0-9-]*:.*");
    private static final Pattern TABLE_RULE = Pattern.compile(":?-+:?");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private static String extension(String path) {
        return path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    public static boolean supports(String path) {
        return path.lastIndexOf('.') > path.lastIndexOf('/') && SUPPORTED_EXTENSIONS.contains(extension(path));
    }

    public void read(String path, InputStream source, Consumer<Chunk> accept) throws IOException {
        if (!supports(path)) throw new FileFormatException("暂不支持该文件格式");
        String ext = extension(path);
        var parts = new Parts(accept);
        var markdown = ext.equals("md") || ext.equals("markdown") ? new Markdown(parts) : null;
        // Reject invalid UTF-8. The caller owns the object stream.
        var reader = new BufferedReader(new InputStreamReader(source, StandardCharsets.UTF_8.newDecoder()));
        for (int n = 1; ; n++) {
            String line = readLine(reader, n);
            if (line == null) break;
            if (n == 1 && line.startsWith("\uFEFF")) line = line.substring(1);
            if (ext.equals("jsonl")) {
                if (!line.isBlank()) readRecord(line, n, parts);
            } else if (markdown != null) {
                markdown.read(line, n);
            } else {
                parts.add(line, n);
            }
        }
        if (markdown != null) markdown.finish();
        parts.flush();
    }

    // BufferedReader.readLine() can exhaust the heap on a malformed file without newlines.
    private static String readLine(BufferedReader reader, int number) throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = reader.read()) != -1) {
            if (c == '\n') break;
            if (c == '\r') {
                reader.mark(1);
                if (reader.read() != '\n') reader.reset();
                break;
            }
            if (c == 0) throw new FileFormatException("第 " + number + " 行含有空字符，请确认文件编码为 UTF-8");
            if (line.length() == MAX_LINE_LENGTH) throw new FileFormatException("第 " + number + " 行过长");
            line.append((char) c);
        }
        return c == -1 && line.isEmpty() ? null : line.toString();
    }

    private static void readRecord(String line, int number, Parts parts) throws IOException {
        JsonNode obj;
        try {
            obj = JSON.readTree(line);
        } catch (JacksonException e) {
            throw new FileFormatException("第 " + number + " 行不是有效的 JSON 对象");
        }
        if (!obj.isObject() || !obj.path("text").isString() || obj.path("text").asString().isBlank()) {
            throw new FileFormatException("第 " + number + " 行缺少非空 text 字段");
        }
        String location = String.join(" · ", Stream.of("path", "section", "id")
                .map(key -> obj.path(key).asString("")).filter(value -> !value.isBlank()).toList());
        parts.section = shorten(location, 512);
        parts.add(obj.path("text").asString(), number);
        JsonNode urls = obj.path("source_urls");
        if (urls.isArray()) {
            for (JsonNode url : urls) {
                if (url.isString() && !url.asString().isBlank()) parts.add(url.asString(), number);
            }
        }
        parts.flush();
    }

    private static String shorten(String text, int max) {
        int end = Math.min(text.length(), max);
        if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end);
    }

    private static final class Parts {
        final Consumer<Chunk> sink;
        String section = "";
        final StringBuilder body = new StringBuilder();
        int start, end;

        Parts(Consumer<Chunk> sink) { this.sink = sink; }

        void add(String line, int n) {
            if (line.isBlank()) { flush(); return; }
            if (!body.isEmpty() && body.length() + line.length() + 1 > CHUNK_LENGTH) flush();
            int offset = 0;
            while (line.length() - offset > CHUNK_LENGTH) {
                int limit = offset + CHUNK_LENGTH;
                if (Character.isHighSurrogate(line.charAt(limit - 1))) limit--;
                sink.accept(new Chunk(line.substring(offset, limit), section, n, n));
                offset = limit;
            }
            if (body.isEmpty()) start = n;
            else body.append('\n');
            body.append(line, offset, line.length());
            end = n;
        }

        void flush() {
            if (!body.isEmpty()) sink.accept(new Chunk(body.toString(), section, start, end));
            body.setLength(0);
        }
    }

    private static final class Markdown {
        final Parts parts;
        final String[] headings = new String[6];
        String possibleHeader, tableHeader, fence;
        boolean possibleFrontMatter, frontMatter;
        int headerLine;

        Markdown(Parts parts) { this.parts = parts; }

        void read(String line, int n) {
            String stripped = line.strip();
            if (n == 1 && stripped.equals("---")) { possibleFrontMatter = true; return; }
            if (possibleFrontMatter) {
                possibleFrontMatter = false;
                frontMatter = YAML_FIELD.matcher(stripped).matches();
                if (frontMatter) parts.section = "文档元数据";
            }
            if (frontMatter) {
                if (stripped.equals("---") || stripped.equals("...")) { parts.flush(); parts.section = ""; frontMatter = false; }
                else parts.add(line, n);
                return;
            }
            if (fence != null) {
                parts.add(line, n);
                if (stripped.startsWith(fence) && stripped.chars().allMatch(c -> c == fence.charAt(0))) fence = null;
                return;
            }
            if (possibleHeader != null) {
                if (isTableRule(stripped)) {
                    parts.flush();
                    tableHeader = possibleHeader.strip();
                    possibleHeader = null;
                    return;
                }
                writePendingHeader();
            }
            if (!stripped.isEmpty() && stripped.contains("|") && tableHeader != null) {
                parts.add(tableHeader + "\n" + line, n);
                parts.flush();
                return;
            }
            tableHeader = null;
            if (stripped.startsWith("```") || stripped.startsWith("~~~")) {
                int count = 1;
                while (count < stripped.length() && stripped.charAt(count) == stripped.charAt(0)) count++;
                fence = stripped.substring(0, count);
                parts.add(line, n);
                return;
            }
            Matcher heading = HEADING.matcher(line);
            if (heading.matches()) {
                parts.flush();
                int level = heading.group(1).length() - 1;
                headings[level] = shorten(heading.group(2).strip(), 160);
                Arrays.fill(headings, level + 1, headings.length, null);
                parts.section = String.join(" / ", Arrays.stream(headings).filter(h -> h != null).toList());
            } else if (stripped.contains("|")) {
                possibleHeader = line;
                headerLine = n;
            } else {
                parts.add(line, n);
            }
        }

        private static boolean isTableRule(String line) {
            if (!line.contains("|")) return false;
            String cells = line.startsWith("|") ? line.substring(1) : line;
            if (cells.endsWith("|")) cells = cells.substring(0, cells.length() - 1);
            return !cells.isBlank() && Arrays.stream(cells.split("\\|", -1))
                    .allMatch(cell -> TABLE_RULE.matcher(cell.strip()).matches());
        }

        private void writePendingHeader() {
            if (possibleHeader != null) parts.add(possibleHeader, headerLine);
            possibleHeader = null;
        }

        void finish() { writePendingHeader(); }
    }
}
