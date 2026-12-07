import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import com.intellij.execution.application.JvmMainMethodRunConfigurationOptions;
import com.intellij.openapi.util.JDOMUtil;
import com.intellij.util.xmlb.XmlSerializer;
import com.intellij.spring.boot.run.SpringBootApplicationRunConfigurationOptions;
import org.jetbrains.jps.model.serialization.java.JpsApplicationRunConfigurationSerializer;

/**
 * <p>用本机 IDEA 的配置序列化器读取隔离测试生成的运行项，只报告不一致的字段名。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class IdeaConfigCheck {
    private IdeaConfigCheck() {
    }

    /**
     * 用对应类型的 IDEA 解析器核对主类、模块、工作目录、开发环境和变量传递。
     *
     * @param args 隔离夹具的运行配置目录
     * @throws Exception 无法读取配置或反序列化失败
     */
    public static void main(String[] args) throws Exception {
        var serializer = new JpsApplicationRunConfigurationSerializer();
        try (var files = Files.newDirectoryStream(Path.of(args[0]), "Ingot_DEV_*.xml")) {
            int count = 0;
            for (Path file : files) {
                var xml = JDOMUtil.load(file).getChild("configuration");
                String service = file.getFileName().toString().replace("Ingot_DEV_", "").replace(".xml", "");
                String expectedMain = "com.ingot.cloud." + service + ".In"
                        + Character.toUpperCase(service.charAt(0)) + service.substring(1) + "Application";
                JvmMainMethodRunConfigurationOptions options;
                if ("SpringBootApplicationConfigurationType".equals(xml.getAttributeValue("type"))) {
                    check("Spring Boot".equals(xml.getAttributeValue("factoryName")), "factory");
                    var spring = XmlSerializer.deserialize(xml, SpringBootApplicationRunConfigurationOptions.class);
                    check(expectedMain.equals(spring.getSpringBootMainClass()), "spring main");
                    check("dev".equals(spring.getActiveProfiles()), "spring profile");
                    options = spring;
                } else {
                    check("Application".equals(xml.getAttributeValue("type")), "type");
                    options = XmlSerializer.deserialize(xml, JvmMainMethodRunConfigurationOptions.class);
                    check(expectedMain.equals(serializer.loadProperties(xml).getMainClass()), "main");
                    check(expectedMain.equals(options.getMainClassName()), "main option");
                    check("-Dspring.profiles.active=dev".equals(options.getVmParameters()), "profile");
                }
                check(xml.getChild("module").getAttributeValue("name").equals(options.getModule()), "module");
                check(options.getWorkingDirectory().startsWith("$PROJECT_DIR$/ingot-service/"), "directory");
                check(!options.isPassParentEnv(), "parent environment");
                Map<String, String> expected = new HashMap<>();
                for (var entry : xml.getChild("envs").getChildren("env")) {
                    expected.put(entry.getAttributeValue("name"), entry.getAttributeValue("value"));
                }
                check(!expected.isEmpty() && expected.equals(options.getEnv()), "environment");
                count++;
            }
            check(count == 6, "service count");
        }
    }

    private static void check(boolean valid, String field) {
        if (!valid) {
            throw new IllegalStateException("IDEA configuration mismatch: " + field);
        }
    }
}
