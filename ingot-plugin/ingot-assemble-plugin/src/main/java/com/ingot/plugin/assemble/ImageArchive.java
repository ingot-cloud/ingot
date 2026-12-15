package com.ingot.plugin.assemble;

import groovy.json.JsonSlurper;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.gradle.api.GradleException;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.*;

/**
 * 流式核对 Docker 导出的 config、层顺序、实际 JAR 和敏感材料，不解包到文件系统。
 * @author jy
 * @since 1.0.0
 */
public final class ImageArchive {
    private ImageArchive() {}

    private static final Pattern PRIVATE = Pattern.compile("-----BEGIN (?:[A-Z0-9 ]* )?PRIVATE KEY-----[\\s\\\\nr]+[A-Za-z0-9+/=]{24,}|AGE-SECRET-KEY-1[0-9A-Z]{45,}|INGOT_SECRET_CANARY_");
    // 即使文件被改名，仍阻止包含标准 32 字节索引密钥的字段密钥环进入公开材料。
    private static final Pattern FIELD_INDEX = Pattern.compile("\"indexKey\"\\s*:\\s*\"[A-Za-z0-9+/]{43}=\"");
    // 仅在点号处分段。下划线和连字符也属于单词，反复按它们分段会让长配置键产生指数级回溯。
    private static final Pattern ASSIGNMENT = Pattern.compile("(?im)^[ \\t]*(?:[\\w-]+(?:\\.[\\w-]+)*[._-])?(?:password|private[-_]?key|client[-_]?secret|access[-_]?token)[ \\t]*[:=][ \\t]*[\"']?(?![\\s$\"'#{}]|$)[^\\r\\n #'\"}]+");
    // Quoted values in public JS, JSON and SQL can embed credentials away from a line boundary.
    private static final Pattern PUBLIC_LITERAL = Pattern.compile("(?i)(?<![a-z0-9_])(?:password|passwd|client[_-]?secret|private[_-]?key|access[_-]?token)[\"']?\\s*[:=]\\s*([\"'])((?!\\$\\{|<|REPLACE_|CHANGE_ME)[^\\s\"']{4,})\\1");
    private static final Pattern STORED_PASSWORD = Pattern.compile("\\$2[aby]\\$[0-9]{2}\\$[./A-Za-z0-9]{53}");
    private static final Set<String> PRIVATE_FILES = Set.of("env.gradle", "local.gradle", ".env", "secrets.json", "id_rsa", "id_ed25519");

    // Netty 与 Nacos 内嵌的 Netty 用这六个已发布 class 自检 TLS 提供者。
    // 精确匹配文件内容；依赖升级或附加任何数据后均重新走扫描。
    private static final Set<String> NETTY_PROBES = Set.of(
            "92efd0094819d31adeaff056cf5ae331c893ea72a69cb2fe8eef59964eefc8b9",
            "b8ca1ec5197b23b75ca5448e7d85691ec3a58a669b71fc0f8164ab1b408435b8",
            "58634873ba394c7add575a570e3c0a9dc08536eea81928c6ed4d418aa188e428",
            "71c40bdd0a3129cd75be73a54f1396854f8e95d939128159d7a0c5ad42d50987",
            "60c37c1acdb2c363a7b4c34f726a2a415746cc1085af9602befbb392fc3b568c",
            "2e1dc9ec03df3319f132b3bce617a30ff46ecbb020546b17e8ca21e8fc25cdd5");
    private static final ThreadLocal<byte[]> BUFFER = ThreadLocal.withInitial(() -> new byte[65536]);

    private static void check(boolean ok, String message) {
        if (!ok) throw new GradleException(message);
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static TarArchiveInputStream tar(Path path) throws IOException {
        return new TarArchiveInputStream(new BufferedInputStream(Files.newInputStream(path)));
    }

    private static Map<?, ?> manifest(Path path, String ref) throws IOException {
        try (var input = tar(path)) {
            TarArchiveEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                if (!entry.getName().equals("manifest.json")) continue;
                var images = (List<?>) new JsonSlurper().parse(input, "UTF-8");
                check(images.size() == 1, "镜像归档必须恰含一个镜像");
                var image = (Map<?, ?>) images.getFirst();
                check(List.of(ref).equals(image.get("RepoTags")), "导出 TAR 标签不匹配");
                return image;
            }
        }
        throw new GradleException("缺少 Docker manifest.json");
    }

    /**
     * 根据本批次镜像 ID、层摘要和已装配 JAR 验证整个离线镜像。
     * @param path Docker save 的输出
     * @param reference 镜像完整标签
     * @param imageId 已核实的镜像 ID
     * @param jarSha 装配 JAR 的 SHA-256
     * @param diffIds 按镜像清单顺序排列的未压缩层摘要
     */
    public static void verify(Path path, String reference, String imageId, String jarSha, List<String> diffIds) throws IOException {
        verify(path, reference, imageId, jarSha, diffIds, true, null);
    }

    /** 首次导出时以本机 ID 为锚点。只有校验过的配置字节摘要可写入交付清单。 */
    public static String verifyLocal(Path path, String reference, String localId, String platform,
                                     String annotatedId, String jarSha, List<String> diffIds) throws IOException {
        return verify(path, reference, annotatedId, jarSha, diffIds, true, new LocalIdentity(localId, platform));
    }

    // docker save 中的 OCI 元数据顺序不固定。只保留已验摘要的清单关系，不缓存层或整个 JSON。
    private static final class LocalIdentity {
        private final String id;
        private final String platform;
        private final Map<String, String> configs = new HashMap<>();
        private String root;
        private String selected;

        LocalIdentity(String id, String platform) {
            check(id != null && id.matches("sha256:[0-9a-f]{64}"), "本机镜像 ID 无效");
            this.id = id;
            this.platform = platform;
        }

        void metadata(String digest, Map<?, ?> value) {
            if (!Integer.valueOf(2).equals(value.get("schemaVersion"))) return;
            if (digest == null) {
                if (value.get("manifests") instanceof List<?> roots && roots.size() == 1
                        && roots.getFirst() instanceof Map<?, ?> descriptor)
                    root = (String) descriptor.get("digest");
            } else if (id.equals(digest) && value.get("manifests") instanceof List<?> manifests) {
                for (Object item : manifests) {
                    if (!(item instanceof Map<?, ?> descriptor) || !(descriptor.get("platform") instanceof Map<?, ?> target)
                            || !platform.equals(target.get("os") + "/" + target.get("architecture"))) continue;
                    check(selected == null && descriptor.get("digest") instanceof String, "镜像索引的目标平台清单不唯一或无效");
                    selected = (String) descriptor.get("digest");
                }
                check(selected != null, "镜像索引缺少目标平台");
            } else if (value.get("config") instanceof Map<?, ?> config && value.get("layers") instanceof List<?>) {
                configs.put(digest, (String) config.get("digest"));
            }
        }

        void verify(String configId) {
            if (id.equals(configId)) return; // 经典存储直接以配置摘要作为本机 ID。
            check(id.equals(root), "归档根清单与本机镜像 ID 不符");
            check(configId.equals(configs.get(selected == null ? id : selected)), "镜像清单与配置摘要不符");
        }
    }

    /**
     * @param inspect 是否扫描层内文件。本仓库构建的镜像必须扫描；
     *                组件清单内的上游镜像只核对身份、平台、层摘要和归档结构
     */
    private static String verify(Path path, String reference, String imageId, String jarSha, List<String> diffIds,
                                 boolean inspect, LocalIdentity local) throws IOException {
        var manifest = manifest(path, reference);
        var layers = (List<?>) manifest.get("Layers");
        check(layers.size() == diffIds.size(), "归档层数与实际镜像不符");
        var expected = new HashMap<String, String>();
        for (int i = 0; i < layers.size(); i++) expected.put((String) layers.get(i), diffIds.get(i));
        var seen = new HashSet<String>();
        String configId = null;
        boolean jar = false;
        try (var input = tar(path)) {
            TarArchiveEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                String name = entry.getName();
                check(seen.add(name) && !name.startsWith("/") && !name.contains("\\")
                        && Arrays.stream(name.split("/")).noneMatch(part -> part.equals("..")), "镜像条目冲突");
                if (entry.isDirectory()) continue;
                check(entry.isFile() && !entry.isLink() && !entry.isSymbolicLink() && !entry.isSparse(), "镜像归档含非常规文件");
                if (name.equals(manifest.get("Config"))) {
                    check(configId == null && entry.getSize() < 16L * 1024 * 1024, "镜像配置重复或过大");
                    byte[] bytes = input.readAllBytes();
                    configId = "sha256:" + HexFormat.of().formatHex(digest().digest(bytes));
                    check(configId.equals(imageId) || (local != null && imageId == null), "镜像配置摘要错误");
                    if (name.startsWith("blobs/sha256/"))
                        check(name.equals("blobs/sha256/" + configId.substring(7)), "镜像配置路径与摘要不符");
                    if (inspect) {
                        Map<?, ?> metadata = (Map<?, ?>) new JsonSlurper().parse(bytes);
                        if (local != null) {
                            check(local.platform.equals(metadata.get("os") + "/" + metadata.get("architecture")), "归档平台不符");
                            check(metadata.get("rootfs") instanceof Map<?, ?> fs && diffIds.equals(fs.get("diff_ids")),
                                    "镜像配置中的层摘要与本机不符");
                        }
                        var runtime = (Map<?, ?>) metadata.get("config");
                        for (Object value : runtime.get("Env") instanceof List<?> env ? env : List.of()) {
                            check(!ASSIGNMENT.matcher(value.toString()).find(), "镜像环境含敏感字段赋值");
                        }
                        scan(new ByteArrayInputStream(bytes), "image config", false);
                    }
                } else if (expected.containsKey(name)) {
                    var stored = new DigestInputStream(input, digest());
                    var buffered = new BufferedInputStream(stored);
                    buffered.mark(2);
                    boolean gzip = buffered.read() == 0x1f && buffered.read() == 0x8b;
                    buffered.reset();
                    var content = new DigestInputStream(gzip ? new GZIPInputStream(buffered) : buffered, digest());
                    if (inspect) jar |= scanLayer(content, jarSha);
                    content.transferTo(OutputStream.nullOutputStream());
                    check(expected.remove(name).equals("sha256:" + HexFormat.of().formatHex(content.getMessageDigest().digest())), "镜像层摘要错误");
                    if (name.startsWith("blobs/sha256/"))
                        check(name.equals("blobs/sha256/" + HexFormat.of().formatHex(stored.getMessageDigest().digest())), "镜像 blob 字节不符");
                } else {
                    // Docker save 同时输出 OCI 清单和经典格式的层元数据。
                    boolean blob = name.matches("blobs/sha256/[a-f0-9]{64}");
                    check(entry.getSize() < 16L * 1024 * 1024 && (blob
                            || Set.of("manifest.json", "index.json", "oci-layout", "repositories").contains(name)
                            || name.matches("[0-9a-f]{64}/(?:VERSION|json)")), "未声明的镜像归档载荷");
                    byte[] metadata = input.readAllBytes();
                    if (blob) {
                        String hash = HexFormat.of().formatHex(digest().digest(metadata));
                        check(name.endsWith(hash), "镜像元数据摘要错误");
                        Object value = new JsonSlurper().parse(metadata);
                        check(value instanceof Map, "镜像元数据格式错误");
                        if (local != null) local.metadata("sha256:" + hash, (Map<?, ?>) value);
                    } else if (local != null && name.equals("index.json")) {
                        local.metadata(null, (Map<?, ?>) new JsonSlurper().parse(metadata));
                    }
                    if (inspect) scan(new ByteArrayInputStream(metadata), name, false);
                }
            }
        }
        check(configId != null && (jarSha == null || jar) && expected.isEmpty(), "镜像缺少本批次的配置、JAR 或层");
        if (local != null) local.verify(configId);
        return configId;
    }

    /** 从离线归档本身核对 ID、原生平台、profile、层和应用 JAR，无需 Docker daemon。 */
    public static void verifyRecorded(Path path, String reference, String id, String platform,
                                      String profile, String jarSha) throws IOException {
        verifyRecorded(path, reference, id, platform, profile, jarSha, true);
    }

    /**
     * 核对组件清单内的上游镜像：单一镜像、标签、镜像 ID、原生平台、各层摘要和归档结构。
     * 上游镜像不是本仓库的构建产物，不做层内文件的秘密扫描。
     */
    public static void verifyUpstream(Path path, String reference, String id, String platform) throws IOException {
        verifyRecorded(path, reference, id, platform, null, null, false);
    }

    private static void verifyRecorded(Path path, String reference, String id, String platform,
                                       String profile, String jarSha, boolean inspect) throws IOException {
        Object config = manifest(path, reference).get("Config");
        try (var input = tar(path)) {
            TarArchiveEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                if (!entry.getName().equals(config)) continue;
                check(entry.getSize() < 16L * 1024 * 1024, "镜像配置过大");
                Map<?, ?> image = (Map<?, ?>) new JsonSlurper().parse(input.readAllBytes());
                check(platform.equals(image.get("os") + "/" + image.get("architecture")), "归档平台不符");
                if (profile != null) {
                    var runtime = (Map<?, ?>) image.get("config");
                    var values = (List<?>) runtime.get("Env");
                    var profiles = values.stream().map(Object::toString).filter(v -> v.matches("^(JAVA_OPTS|JDK_JAVA_OPTIONS|JAVA_TOOL_OPTIONS)=.*"))
                            .flatMap(v -> Arrays.stream(v.substring(v.indexOf('=') + 1).split("\\s+")))
                            .filter(v -> v.startsWith("-Dspring.profiles.active=")).toList();
                    check(profiles.equals(List.of("-Dspring.profiles.active=" + profile)), "归档 profile 不符");
                }
                var layers = (List<?>) ((Map<?, ?>) image.get("rootfs")).get("diff_ids");
                verify(path, reference, id, jarSha, layers.stream().map(Object::toString).toList(), inspect, null);
                return;
            }
        }
        throw new GradleException("归档缺少镜像配置");
    }

    /** 对明确选入的公开载荷执行与镜像相同的秘密标记、私钥及配置检查。 */
    public static void scanPublic(Path path, String name) throws IOException {
        checkName(name);
        String lower = name.toLowerCase(Locale.ROOT);
        String file = lower.substring(lower.lastIndexOf('/') + 1);
        check(Arrays.stream(lower.split("/")).noneMatch(part -> Set.of(".idea",".git",".gradle","node_modules",".ssh",".docker").contains(part))
                && !Set.of("inputs.env","compose.env","env.gradle","local.gradle","secrets.json",".manifest.json",
                ".previous.json","credentials","result.json","config.json.lock").contains(file)
                && !file.startsWith(".env") && !file.endsWith(".log") && !file.endsWith(".lock")
                && !file.matches(".*\\.(?:key|p12|pfx|jks|kdbx|tar|tgz|gz|br|zip|jar|7z)"), "公开材料包含受限文件 " + name);
        boolean literals = lower.matches(".*\\.(?:sql|js|mjs|cjs|json|html|css|map|ya?ml|properties|template|conf)");
        try (var stream = Files.newInputStream(path)) {
            scan(stream, name, configuration(name) || name.endsWith(".template"), literals);
        }
    }

    private static boolean scanLayer(InputStream stream, String jarSha) throws IOException {
        // TAR 会跳过块间填充；摘要必须包含这些字节。
        var layer = new TarArchiveInputStream(new FilterInputStream(stream) {
            @Override public long skip(long count) throws IOException {
                return Math.max(0, read(BUFFER.get(), 0, (int) Math.min(count, BUFFER.get().length)));
            }
        });
        boolean jar = false;
        TarArchiveEntry entry;
        while ((entry = layer.getNextEntry()) != null) {
            if (entry.isDirectory()) continue;
            String name = entry.getName().replaceFirst("^(?:\\./|/)+", "");
            checkName(name);
            check(!Set.of(".wh.app", "app/.wh.app.jar", "app/.wh..wh..opq", ".wh..wh..opq").contains(name),
                    "镜像层隐藏了服务 JAR");
            if (jarSha != null && name.equals("app/app.jar")) {
                check(entry.isFile() && !entry.isLink() && !entry.isSymbolicLink(), "服务 JAR 必须为常规文件");
                var app = new DigestInputStream(layer, digest());
                scanJar(app, 0);
                app.transferTo(OutputStream.nullOutputStream());
                check(jarSha.equals(HexFormat.of().formatHex(app.getMessageDigest().digest())), "镜像所含 JAR 与本次装配不同");
                jar = true;
            } else {
                scan(layer, name, name.startsWith("app/") && configuration(name));
            }
        }
        return jar;
    }

    private static boolean configuration(String name) {
        String file = name.substring(name.lastIndexOf('/') + 1);
        // 这些依赖和应用资源用认证字段名作为翻译键；仍扫描其内容中的密钥和秘密标记。
        if ((name.contains("i18n/") || name.startsWith("org/springframework/security/"))
                && file.matches("messages(?:_[a-zA-Z_]+)?\\.properties")) return false;
        if (name.startsWith("org/apache/tomcat/") && file.startsWith("LocalStrings")) return false;
        if (name.equals("com/mysql/cj/LocalizedErrorMessages.properties")) return false;
        return name.endsWith(".yml") || name.endsWith(".yaml") || name.endsWith(".properties") || name.endsWith(".env");
    }

    private static void checkName(String path) {
        String basename = path.substring(path.lastIndexOf('/') + 1);
        check(!PRIVATE_FILES.contains(basename) && !basename.equalsIgnoreCase("field-keys.json")
                && !("/" + path.toLowerCase(Locale.ROOT)).contains("/field-keys/"), "镜像包含受控配置文件 " + basename);
    }

    private static void scanJar(InputStream input, int depth) throws IOException {
        check(depth <= 6, "镜像 JAR 嵌套过深");
        try (var zip = new ZipInputStream(new FilterInputStream(input) {
            @Override public void close() { /* 外层归档继续读取后续条目。 */ }
        })) {
            scanEntries(zip, depth);
        }
    }

    private static void scanEntries(ZipInputStream zip, int depth) throws IOException {
        ZipEntry entry;
        while ((entry = zip.getNextEntry()) != null) {
            if (entry.isDirectory()) continue;
            String name = entry.getName();
            checkName(name);
            if (name.endsWith(".jar")) scanJar(zip, depth + 1);
            else if (name.contains("netty/handler/ssl/") && name.endsWith(".class") && entry.getSize() <= 131072) {
                byte[] bytes = zip.readNBytes(131073);
                if (!NETTY_PROBES.contains(HexFormat.of().formatHex(digest().digest(bytes)))) {
                    scan(new SequenceInputStream(new ByteArrayInputStream(bytes), new FilterInputStream(zip) {
                        @Override public void close() {}
                    }), name, false);
                }
            } else scan(zip, name, configuration(name));
        }
    }

    private static void scan(InputStream input, String name, boolean settings) throws IOException {
        scan(input, name, settings, false);
    }

    private static void scan(InputStream input, String name, boolean settings, boolean publicLiterals) throws IOException {
        byte[] block = BUFFER.get();
        String tail = "";
        int size;
        while ((size = input.read(block)) != -1) {
            String text = tail + new String(block, 0, size, StandardCharsets.ISO_8859_1);
            check(!PRIVATE.matcher(text).find() && !FIELD_INDEX.matcher(text).find() && (!settings || !ASSIGNMENT.matcher(text).find())
                    && (!publicLiterals || !PUBLIC_LITERAL.matcher(text).find() && !STORED_PASSWORD.matcher(text).find()), "镜像内容扫描发现敏感材料 " + name);
            tail = text.substring(Math.max(0, text.length() - 256));
        }
    }
}
