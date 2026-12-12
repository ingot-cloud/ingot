package com.ingot.env;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.regex.Pattern;

import org.yaml.snakeyaml.*;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.*;

/**
 * <p>环境文件、历史摘要和保留注释的配置读写。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class Formats {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern ENTRY = Pattern.compile("(?:export\\s+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)");
    static final Pattern PLACEHOLDER = Pattern.compile("CHANGE_ME|REPLACE_WITH|^<[^>]+>$", Pattern.CASE_INSENSITIVE);

    /**
     * <p>只包含可直接展示的提示，底层解析异常不回显。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    static final class Problem extends RuntimeException {
        Problem(String message) {
            super(message);
        }
    }

    static void require(boolean ok, String message) {
        if (!ok) throw new Problem(message);
    }

    static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static Map<String, Object> map(Object obj) {
        require(obj instanceof Map<?, ?>, "请核对配置映射或缺失字段");
        var result = new TreeMap<String, Object>();
        ((Map<?, ?>) obj).forEach((k, v) -> {
            require(k instanceof String, "配置键须为字符串");
            result.put((String) k, v);
        });
        return result;
    }

    static Map<String, String> strings(Object obj) {
        var result = new TreeMap<String, String>();
        map(obj).forEach((k, v) -> {
            require(v instanceof String, "请核对材料和版本映射格式");
            result.put(k, (String) v);
        });
        return result;
    }

    static Object at(Object obj, String path) {
        for (String k : path.split("\\.")) {
            if (!(obj instanceof Map<?, ?> m)) return null;
            obj = m.get(k);
        }
        return obj;
    }

    static Map<String, Object> json(String text) {
        try {
            return map(JSON.readValue(text, Object.class));
        } catch (IOException ex) {
            throw new Problem("JSON 格式错误或键重复，请核对本机材料与记录");
        }
    }

    static String quote(String s) {
        try {
            return JSON.writeValueAsString(s);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    // 清单和材料文件使用两空格缩进和 UTF-8，快照摘要使用 ASCII 转义与单行分隔符。两种写法都参与摘要，不要改动。
    static String dump(Object obj) {
        return encode(obj, 0) + "\n";
    }

    static String fingerprint(Object obj) {
        return hash(encode(obj, -1));
    }

    private static String encode(Object obj, int depth) {
        if (obj instanceof String s) {
            String q = quote(s);
            if (depth >= 0) return q;
            var out = new StringBuilder();
            for (char c : q.toCharArray()) {
                if (c < 127) out.append(c);
                else out.append("\\u").append(HexFormat.of().toHexDigits(c));
            }
            return out.toString();
        }
        boolean mapping = obj instanceof Map<?, ?>;
        if (!mapping && !(obj instanceof Collection<?>)) return String.valueOf(obj);
        int next = depth < 0 ? -1 : depth + 1;
        String pad = depth < 0 ? "" : "\n" + "  ".repeat(next);
        var parts = new ArrayList<String>();
        if (mapping) map(obj).forEach((k, v) -> parts.add(encode(k, next) + ": " + encode(v, next)));
        else for (Object v : (Collection<?>) obj) parts.add(encode(v, next));
        String body = parts.isEmpty() ? "" : pad + String.join(depth < 0 ? ", " : "," + pad, parts)
                + (depth < 0 ? "" : "\n" + "  ".repeat(depth));
        return (mapping ? "{" : "[") + body + (mapping ? "}" : "]");
    }

    static Map<String, String> parse(String text, String source) {
        var result = new TreeMap<String, String>();
        int number = 0;
        for (String raw : text.replaceFirst("^\\uFEFF", "").split("\n")) {
            number++;
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            var match = ENTRY.matcher(line);
            String where = source + ":" + number;
            require(match.matches(), where + " 请使用 NAME=value");
            String name = match.group(1), value = match.group(2).strip();
            require(!result.containsKey(name), where + " " + name + " 重复");
            if (value.startsWith("'") || value.startsWith("\"")) {
                String q = value.substring(0, 1);
                require(value.length() >= 2 && value.endsWith(q), where + " 引号不完整");
                value = value.substring(1, value.length() - 1).replace("\\" + q, q);
            }
            require(value.codePoints().noneMatch(Character::isISOControl), where + " 只支持可打印值");
            result.put(name, value);
        }
        return result;
    }

    static String env(Map<String, String> row) {
        var out = new StringBuilder();
        new TreeMap<>(row).forEach((k, v) -> {
            require(v.equals(v.strip()) && !v.endsWith("\\") && !v.contains("\\'")
                    && v.codePoints().noneMatch(Character::isISOControl), k + " 无法无损传递");
            out.append(k).append('=').append(v.matches("[\\p{L}\\p{N}_./,:@+=-]*")
                    ? v : "'" + v.replace("'", "\\'") + "'").append('\n');
        });
        return out.toString();
    }

    private static Yaml parser() {
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        return new Yaml(new SafeConstructor(options), new org.yaml.snakeyaml.representer.Representer(new DumperOptions()),
                new DumperOptions(), options);
    }

    static Map<String, Object> yaml(String text, String name) {
        try {
            return map(parser().load(text));
        } catch (RuntimeException e) {
            throw new Problem(name + " YAML 格式错误或键重复");
        }
    }

    static String replace(String text, Map<List<String>, String> edits) {
        Node root = parser().compose(new StringReader(text));
        var replacements = new TreeMap<Integer, Map.Entry<Integer, String>>(Comparator.reverseOrder());
        for (var edit : edits.entrySet()) {
            Node node = root;
            for (String key : edit.getKey()) {
                if (node instanceof SequenceNode sequence && key.matches("[0-9]+")) {
                    node = sequence.getValue().get(Integer.parseInt(key));
                    continue;
                }
                node = ((MappingNode) node).getValue().stream()
                        .filter(t -> ((ScalarNode) t.getKeyNode()).getValue().equals(key))
                        .findFirst().orElseThrow().getValueNode();
            }
            require(node instanceof ScalarNode && node.getAnchor() == null, "待填字段必须是独立 YAML 标量");
            int start = text.offsetByCodePoints(0, node.getStartMark().getIndex());
            int end = text.offsetByCodePoints(0, node.getEndMark().getIndex());
            replacements.put(start, Map.entry(end, quote(edit.getValue())));
        }
        var out = new StringBuilder(text);
        replacements.forEach((start, pair) -> out.replace(start, pair.getKey(), pair.getValue()));
        return out.toString();
    }

    static String file(Path path) throws IOException {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS), "请核对文件 " + path);
        return Files.readString(path);
    }
}
