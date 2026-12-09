package com.ingot.env;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.ingot.env.Formats.hash;
import static com.ingot.env.Formats.require;

/**
 * <p>把已生成的 Nacos 快照发布到选定环境。缺失则创建，一致则跳过，不同默认拒绝。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class NacosPublisher {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final String base;
    private final String namespace;
    private final String group;
    private String token;

    NacosPublisher(String address, String namespace, String group, String username, String password) throws Exception {
        this.base = base(address);
        this.namespace = namespace == null || namespace.isBlank() ? "ingot" : namespace;
        this.group = group;
        require(username != null && !username.isBlank() && password != null && !password.isBlank(), "缺少 Nacos 账号或密码");
        token = login(username, password);
    }

    /**
     * 发布快照中的 Data ID。返回新建和跳过的数量。
     */
    int[] publish(Path snapshot, List<String> names, boolean overwrite) throws Exception {
        if (!"public".equals(namespace)) ensureNamespace();
        int created = 0;
        int skipped = 0;
        var conflicts = new ArrayList<String>();
        for (String name : names) {
            String content = Files.readString(snapshot.resolve(name));
            String remote = read(name);
            if (remote == null) {
                write(name, content);
                created++;
            } else if (hash(content).equals(hash(remote))) {
                skipped++;
            } else if (overwrite) {
                write(name, content);
                created++;
            } else conflicts.add(name);
        }
        require(conflicts.isEmpty(), "Nacos 已有不同配置，未覆盖: " + conflicts + "。确认后可把 initialize.overwrite 设为 true");
        return new int[]{created, skipped};
    }

    private void ensureNamespace() throws Exception {
        JsonNode list = request("GET", "admin/core/namespace/list", Map.of()).get("data");
        require(list != null && list.isArray(), "Nacos namespace 列表无法识别");
        for (JsonNode item : list) {
            String id = item.path("namespace").asText("");
            if (namespace.equals(id)) return;
        }
        JsonNode created = request("POST", "admin/core/namespace", Map.of(
                "namespaceId", namespace, "namespaceName", namespace, "namespaceDesc", "ingot"));
        require(created.path("data").asBoolean(false), "Nacos namespace 创建失败");
    }

    private String read(String name) throws Exception {
        JsonNode body = request("GET", "admin/cs/config", Map.of(
                "namespaceId", namespace, "groupName", group, "dataId", name));
        if (body.path("code").asInt() == 20004) return null;
        JsonNode row = body.get("data");
        require(row != null && name.equals(row.path("dataId").asText()) && group.equals(row.path("groupName").asText()),
                "Nacos 回读身份错误 " + name);
        return row.path("content").asText();
    }

    private void write(String name, String content) throws Exception {
        JsonNode body = request("POST", "admin/cs/config", Map.of(
                "namespaceId", namespace, "groupName", group, "dataId", name, "type", "yaml", "content", content));
        require(body.path("data").asBoolean(false), "Nacos 发布失败 " + name);
        String remote = read(name);
        require(remote != null && hash(content).equals(hash(remote)), "Nacos 发布后回读失败 " + name);
    }

    private String login(String username, String password) throws Exception {
        JsonNode body = request("POST", "auth/user/login", Map.of("username", username, "password", password));
        String access = body.path("accessToken").asText("");
        if (access.isBlank()) access = body.path("data").path("accessToken").asText("");
        require(!access.isBlank(), "Nacos 登录失败");
        return access;
    }

    private JsonNode request(String method, String path, Map<String, String> fields) throws Exception {
        String form = form(fields);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(20));
        if (token != null) builder.header("accessToken", token);
        if ("GET".equals(method)) builder.GET();
        else builder.header("Content-Type", "application/x-www-form-urlencoded").method(method,
                HttpRequest.BodyPublishers.ofString(form));
        URI target = "GET".equals(method) && !form.isEmpty() ? URI.create(base + path + "?" + form) : URI.create(base + path);
        builder.uri(target);
        HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode body;
        try {
            body = JSON.readTree(response.body());
        } catch (Exception e) {
            throw new Formats.Problem("Nacos 接口返回无法识别 (" + response.statusCode() + ")");
        }
        if (body.path("code").asInt(-1) == 20004) return body;
        require(body.path("code").asInt(-1) == 0 || body.hasNonNull("accessToken"),
                "Nacos 接口拒绝请求 (" + response.statusCode() + ")");
        return body;
    }

    private static String form(Map<String, String> fields) {
        var encoded = new LinkedHashMap<String, String>();
        fields.forEach((key, value) -> encoded.put(URLEncoder.encode(key, StandardCharsets.UTF_8),
                URLEncoder.encode(value, StandardCharsets.UTF_8)));
        return encoded.entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue())
                .reduce((left, right) -> left + "&" + right).orElse("");
    }

    private static String base(String address) {
        String first = address.split(",")[0].trim();
        require(!first.isBlank() && !first.contains("@"), "Nacos 地址无效");
        if (!first.contains("://")) first = "http://" + first;
        URI uri = URI.create(first);
        require(("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) && uri.getHost() != null
                && uri.getRawQuery() == null && (uri.getPath() == null || uri.getPath().isBlank() || "/nacos".equals(uri.getPath())),
                "Nacos 地址无效");
        String root = uri.getScheme() + "://" + uri.getAuthority();
        return root + "/nacos/v3/";
    }
}
