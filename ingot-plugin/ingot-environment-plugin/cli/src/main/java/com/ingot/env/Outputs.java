package com.ingot.env;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import javax.xml.stream.*;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Formats.*;

/**
 * <p>生成运行文件、快照和 IDEA 启动项。相同输入得到逐字节相同的输出，供清单比对。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class Outputs {
    static final String IDEA = "idea/", SNAPSHOT = "nacos/", TITLE = "Ingot DEV ";
    static final String MANAGED_MARK = "<!-- Managed by Ingot services-env -->";

    static String ideaPath(String s) {
        return IDEA + "Ingot_DEV_" + s + ".xml";
    }

    static String runtimePath(String s) {
        return Environment.RUNTIME + "/" + s + ".env";
    }

    static Map<String, String> build(Contract c, Map<String, String> snapshot, Map<String, Map<String, String>> rows,
                                     DevSettings.Idea type) {
        var files = new TreeMap<String, String>();
        var common = new TreeMap<>(rows.get(AUTH));
        common.entrySet().removeIf(e -> rows.values().stream().anyMatch(row -> !e.getValue().equals(row.get(e.getKey()))));
        files.put(runtimePath(Environment.COMMON), env(common));
        rows.forEach((s, row) -> {
            var own = new TreeMap<>(row);
            own.keySet().removeAll(common.keySet());
            files.put(runtimePath(s), env(own));
            if (DEV.equals(c.env) && type != DevSettings.Idea.DISABLED) files.put(ideaPath(s), idea(s, row, type));
        });
        snapshot.forEach((n, v) -> files.put(SNAPSHOT + c.group + "/" + n, v));
        return files;
    }

    private static String xml(String value) {
        require(!value.matches(".*[$][A-Za-z_]\\w*[$].*"), "环境值含 IDEA 路径宏，无法无损传递");
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String idea(String s, Map<String, String> row, DevSettings.Idea type) {
        boolean spring = type == DevSettings.Idea.SPRING_BOOT;
        var entries = new StringBuilder();
        new TreeMap<>(row).forEach((key, value) -> entries.append("      <env name=\"").append(xml(key))
                .append("\" value=\"").append(xml(value)).append("\" />\n"));
        return """
                <component name="ProjectRunConfigurationManager">
                  %s
                  <configuration default="false" name="%s" type="%s" factoryName="%s">
                    <module name="ingot.%s.main" />
                    <option name="%s" value="com.ingot.cloud.%s.In%sApplication" />
                    <option name="WORKING_DIRECTORY" value="$PROJECT_DIR$/%s" />
                    <option name="%s" value="%s" />
                    <option name="PASS_PARENT_ENVS" value="false" />
                    <envs>
                %s    </envs>
                    <method v="2">
                      <option name="Make" enabled="true" />
                    </method>
                  </configuration>
                </component>
                """.formatted(MANAGED_MARK, TITLE + s, spring ? "SpringBootApplicationConfigurationType" : "Application",
                spring ? "Spring Boot" : "Application", module(s).replace('/', '.') + (AUDIT.equals(s) ? "-service" : ""),
                spring ? "SPRING_BOOT_MAIN_CLASS" : "MAIN_CLASS_NAME", s,
                s.substring(0, 1).toUpperCase(Locale.ROOT) + s.substring(1), module(s),
                spring ? "ACTIVE_PROFILES" : "VM_PARAMETERS", spring ? DEV : "-Dspring.profiles.active=dev", entries);
    }

    static void checkIdea(Path root, Path idea) throws IOException {
        var files = new ArrayList<Path>();
        for (Path dir : List.of(idea, root.resolve(".run"))) {
            if (Files.notExists(dir)) continue;
            try (var stream = Files.newDirectoryStream(dir, dir.equals(idea) ? "*.xml" : "*.run.xml")) {
                for (Path path : stream) {
                    if (!dir.equals(idea) || ALL_SERVICES.stream().noneMatch(s -> path.getFileName().toString()
                            .equals(ideaPath(s).substring(IDEA.length())))) files.add(path);
                }
            }
        }
        Path workspace = root.resolve(".idea/workspace.xml");
        if (Files.exists(workspace)) files.add(workspace);
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        for (Path path : files) {
            try (var in = Files.newInputStream(path)) {
                var reader = factory.createXMLStreamReader(in);
                while (reader.hasNext()) {
                    if (reader.next() != XMLStreamConstants.START_ELEMENT || !"configuration".equals(reader.getLocalName()))
                        continue;
                    String name = reader.getAttributeValue(null, "name");
                    require(ALL_SERVICES.stream().noneMatch(s -> (TITLE + s).equals(name)), "IDEA 同名配置冲突，请另存 " + path);
                }
                reader.close();
            } catch (XMLStreamException e) {
                throw new Problem("无法核对 IDEA 配置名称，请检查 " + path);
            }
        }
    }
}
