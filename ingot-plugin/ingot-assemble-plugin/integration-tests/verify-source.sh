#!/usr/bin/env bash
# 在同次检出装配真实模块，再用独立 Maven 消费方验证插件发布。所有验证产物放在临时目录。
set -euo pipefail
tests=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
plugin=$(dirname "$tests")
root=$(cd "$plugin/../.." && pwd -P)
fixture=$(mktemp -d)
trap 'rm -rf -- "$fixture"' EXIT
export INGOT_ASSEMBLE_FIXTURE="$fixture"

cat > "$fixture/verify.gradle" <<'GRADLE'
import java.nio.file.Files
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

gradle.projectsEvaluated {
    def gateway = gradle.rootProject.findProject(':ingot-service:ingot-gateway')
    if (!gateway) return
    def plugins = ['ingot-environment-plugin', 'ingot-assemble-plugin', 'ingot-release-plugin']
    plugins.each { name ->
        assert gradle.includedBuild(name).projectDir.canonicalFile == new File(gradle.rootProject.projectDir, 'ingot-plugin/' + name).canonicalFile
    }
    def classpath = gradle.rootProject.buildscript.configurations.classpath.incoming.resolutionResult
    assert !classpath.allComponents.any { it.id instanceof ModuleComponentIdentifier &&
            it.id.group == 'com.ingot' && it.id.module in plugins }
    gateway.tasks.named('ingotAssemble').configure {
        outputDirPath = new File(System.getenv('INGOT_ASSEMBLE_FIXTURE'), 'out').path
        doLast {
            def original = gateway.tasks.named('bootJar').get().archiveFile.get().asFile
            def packaged = new File(outputDirPath, "${gateway.name}/${gateway.name}.jar")
            assert Files.mismatch(original.toPath(), packaged.toPath()) == -1L
            logger.lifecycle("Verified source plugin and ${original.name}")
        }
    }
}
GRADLE
cd "$root"
./gradlew --offline --console=plain -I "$fixture/verify.gradle" :ingot-service:ingot-gateway:ingotAssemble
./gradlew --offline --console=plain -p "$plugin" "-Dmaven.repo.local=$fixture/m2" publishToMavenLocal

mkdir -p "$fixture/consumer/src/main/java"
cat > "$fixture/consumer/settings.gradle" <<'GRADLE'
pluginManagement { repositories { mavenLocal(); mavenCentral() } }
rootProject.name = 'smoke'
GRADLE
version=$(sed -n 's/^MODULE_VERSION=//p' "$plugin/gradle.properties")
[[ "$version" =~ ^[0-9a-zA-Z][0-9a-zA-Z.+_-]*$ ]]
cat > "$fixture/consumer/build.gradle" <<GRADLE
plugins {
    id 'java'
    id 'com.ingot.plugin.assemble' version '$version'
}
version = '1.0'
GRADLE
echo 'class Smoke {}' > "$fixture/consumer/src/main/java/Smoke.java"
./gradlew --offline --console=plain -p "$fixture/consumer" "-Dmaven.repo.local=$fixture/m2" ingotAssemble
cmp "$fixture/consumer/build/libs/smoke-1.0.jar" "$fixture/consumer/output/smoke/smoke.jar"
echo 'PASS source build, isolated Maven publication and external plugin consumer'
