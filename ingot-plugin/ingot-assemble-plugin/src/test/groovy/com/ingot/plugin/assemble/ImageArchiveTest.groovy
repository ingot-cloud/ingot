package com.ingot.plugin.assemble

import groovy.json.JsonOutput
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.gradle.api.GradleException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

import java.nio.file.Path
import java.security.MessageDigest

import static groovy.test.GroovyAssert.shouldFail

/** 不依赖 Docker 存储驱动，分别构造经典、清单和多平台索引归档。 */
class ImageArchiveTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder()
    private static final String REF = 'example.test/tool:fixture'
    private static final String PLATFORM = 'linux/arm64'
    private final Map<String, String> files = [:]
    private final String config = blob([os:'linux', architecture:'arm64', config:[Env:[]], rootfs:[diff_ids:[]]])

    private static String path(String id) { 'blobs/sha256/' + id.substring(7) }

    private String blob(Map value) {
        String json = JsonOutput.toJson(value)
        String id = 'sha256:' + MessageDigest.getInstance('SHA-256').digest(json.getBytes('UTF-8')).encodeHex()
        files[path(id)] = json
        return id
    }

    private String manifest(String target = config) {
        blob([schemaVersion:2, config:[digest:target], layers:[]])
    }

    private Path archive(String root, String configFile = path(config)) {
        if (root) files['index.json'] = JsonOutput.toJson([schemaVersion:2, manifests:[[digest:root]]])
        files['manifest.json'] = JsonOutput.toJson([[RepoTags:[REF], Config:configFile, Layers:[]]])
        def tar = temp.newFile()
        new TarArchiveOutputStream(tar.newOutputStream()).withCloseable { out ->
            files.each { name, content ->
                byte[] bytes = content.getBytes('UTF-8')
                def entry = new TarArchiveEntry(name)
                entry.size = bytes.length
                out.putArchiveEntry(entry)
                out.write(bytes)
                out.closeArchiveEntry()
            }
        }
        return tar.toPath()
    }

    private static String verify(Path tar, String id, String annotation = null) {
        ImageArchive.verifyLocal(tar, REF, id, PLATFORM, annotation, null, [])
    }

    @Test void classicConfigId() {
        String file = config.substring(7) + '.json'
        files[file] = files.remove(path(config))
        def tar = archive(null, file)
        assert verify(tar, config) == config
        shouldFail(GradleException) { verify(tar, 'sha256:' + '0' * 64) }
    }

    @Test void manifestWithAndWithoutAnnotation() {
        String id = manifest()
        def tar = archive(id)
        assert verify(tar, id) == config
        assert verify(tar, id, config) == config
        shouldFail(GradleException) { verify(tar, id, id) }
        ImageArchive.verifyRecorded(tar, REF, config, PLATFORM, null, null)
        shouldFail(GradleException) { ImageArchive.verifyRecorded(tar, REF, id, PLATFORM, null, null) }
    }

    @Test void indexSelectsExactlyOneMatchingPlatform() {
        def arm = [digest:manifest(), platform:[os:'linux', architecture:'arm64']]
        def amd = [digest:'sha256:' + '1' * 64, platform:[os:'linux', architecture:'amd64']]
        String id = blob([schemaVersion:2, manifests:[amd, arm]])
        assert verify(archive(id), id) == config
        for (entries in [[amd], [arm, arm]]) {
            String invalid = blob([schemaVersion:2, manifests:entries])
            shouldFail(GradleException) { verify(archive(invalid), invalid) }
        }
    }

    @Test void rejectsUnboundConfigAndRoot() {
        String good = manifest()
        String other = manifest('sha256:' + '2' * 64)
        def tar = archive(other)
        shouldFail(GradleException) { verify(tar, other, config) }
        shouldFail(GradleException) { verify(tar, good, config) }
        files.remove(path(other))
        shouldFail(GradleException) { verify(archive(other), other) }
    }

    @Test void rejectsChangedManifestAndConfigBytes() {
        String id = manifest()
        files[path(id)] += ' '
        shouldFail(GradleException) { verify(archive(id), id) }
        files[path(id)] = files[path(id)].trim()
        files[path(config)] += ' '
        shouldFail(GradleException) { verify(archive(id), id) }
    }
}
