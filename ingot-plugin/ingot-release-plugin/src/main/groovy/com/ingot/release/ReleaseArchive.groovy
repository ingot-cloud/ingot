package com.ingot.release

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.apache.commons.compress.archivers.tar.*
import org.gradle.api.GradleException

import java.nio.channels.FileChannel
import java.nio.file.*
import java.security.DigestInputStream
import java.security.MessageDigest
import java.text.Normalizer
import java.util.zip.*

/** 发布使用的单根归档、逐文件清单和原子公布。 */
class ReleaseArchive {
    static void check(boolean ok, String message) {
        if (!ok) throw new GradleException(message)
    }

    static String segment(String value) {
        check(value != null && value ==~ /[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}/ && portable(value), '发布标识不可用')
        return value
    }

    private static boolean portable(String part) {
        return part && !(part in ['.', '..']) && !(part =~ /[\x00-\x1f\x7f<>:"\\|?*]/).find() &&
                !part.endsWith(' ') && !part.endsWith('.') && !(part ==~ /(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\..*)?/)
    }

    static String relative(String name) {
        check(name != null && name.length() <= 1024 && name.split('/', -1).every { portable(it) } &&
                Normalizer.isNormalized(name, Normalizer.Form.NFC), '归档内有非法文件名')
        return name
    }

    static String sha(Path path) {
        def digest = MessageDigest.getInstance('SHA-256')
        Files.newInputStream(path).withCloseable { new DigestInputStream(it, digest).transferTo(OutputStream.nullOutputStream()) }
        return digest.digest().encodeHex().toString()
    }

    static String sha(byte[] bytes) {
        return MessageDigest.getInstance('SHA-256').digest(bytes).encodeHex().toString()
    }

    static String json(Object value) { JsonOutput.prettyPrint(JsonOutput.toJson(value)) + '\n' }

    static Map read(Path file) {
        check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= 32L * 1024 * 1024, "缺少或无效的 ${file.fileName}")
        return new JsonSlurper().parse(file.toFile(), 'UTF-8') as Map
    }

    static List<String> files(Path root) {
        Files.walk(root).withCloseable { stream ->
            stream.filter { it != root }.map { p ->
                check(!Files.isSymbolicLink(p) && (Files.isDirectory(p) || Files.isRegularFile(p)), '输入目录含链接或特殊文件')
                Files.isRegularFile(p) ? relative(root.relativize(p).toString().replace(File.separator, '/')) : ''
            }.filter { !it.empty }.sorted().toList()
        }
    }

    static void copy(Path from, Path to) {
        check(Files.isRegularFile(from, LinkOption.NOFOLLOW_LINKS) && from == from.toFile().canonicalFile.toPath(), "缺少常规文件或输入含链接 ${from.fileName}")
        Files.createDirectories(to.parent)
        Files.copy(from, to)
    }

    static void put(Path root, String name, String text) {
        def target = root.resolve(relative(name))
        Files.createDirectories(target.parent)
        Files.writeString(target, text, StandardOpenOption.CREATE_NEW)
    }

    static Map inventory(Path root, Collection<String> names) {
        def result = new TreeMap()
        names.each { n ->
            def p = root.resolve(n)
            result[n] = [size:Files.size(p), sha256:sha(p)]
        }
        return result
    }

    static void member(TarArchiveOutputStream tar, String name, long size, boolean executable, InputStream source) {
        def entry = new TarArchiveEntry(name)
        entry.size = size
        entry.modTime = 0L
        entry.mode = executable ? 0755 : 0644
        tar.putArchiveEntry(entry)
        source.transferTo(tar)
        tar.closeArchiveEntry()
    }

    static String name(Map m) {
        def parts = [m.version, m.environment, m.scope, m.platformId, m.transport, m.buildId]
        if (m.kind == 'delivery') parts.addAll([m.customer, m.batch])
        parts.each { segment(it as String) }
        String stem = 'ingot-' + parts.join('-')
        check(stem.length() < 240, '归档文件名过长')
        return stem
    }

    static Map publish(Path root, Map manifest, Path output) {
        String stem = name(manifest)
        manifest.files = inventory(root, files(root))
        put(root, 'manifest.json', json(manifest))
        Map entries = new TreeMap(manifest.files)
        entries.putAll(inventory(root, ['manifest.json']))
        put(root, 'SHA256SUMS', entries.collect { k,v -> "${v.sha256}  ${k}\n" }.join(''))
        entries.putAll(inventory(root, ['SHA256SUMS']))
        Path parent = output.resolve("${manifest.environment}/${manifest.version}/${manifest.buildId}/${manifest.platformId}/${manifest.transport}/${manifest.scope}")
        Path target = manifest.kind == 'standard' ? parent.resolve('standard') :
                parent.resolve("deliveries/${manifest.customer}/${manifest.batch}")
        check(target.toFile().canonicalFile.toPath() == target, '发布输出路径包含链接')
        Files.createDirectories(target.parent)
        def stage = Files.createTempDirectory(target.parent, '.assembling-')
        try {
            def archive = stage.resolve(stem + '.tar.gz')
            Files.newOutputStream(archive).withCloseable { raw ->
                new TarArchiveOutputStream(new GZIPOutputStream(new BufferedOutputStream(raw), 131072)).withCloseable { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
                    entries.each { n, f ->
                        Files.newInputStream(root.resolve(n)).withCloseable { source ->
                            def digest = MessageDigest.getInstance('SHA-256')
                            member(tar, stem + '/' + n, f.size as long, n.endsWith('.sh'), new DigestInputStream(source, digest))
                            check(digest.digest().encodeHex().toString() == f.sha256, "归档期间文件变化 ${n}")
                        }
                    }
                }
            }
            Map result = [archive:target.resolve(archive.fileName).toString(), size:Files.size(archive),
                          sha256:sha(archive), files:entries, kind:manifest.kind, environment:manifest.environment,
                          buildId:manifest.buildId, batch:manifest.batch]
            put(stage, 'result.json', json(result))
            FileChannel.open(target.parent.resolve('.publish.lock'), StandardOpenOption.CREATE, StandardOpenOption.WRITE).withCloseable { channel ->
                channel.lock().withCloseable {
                    if (Files.exists(target)) {
                        check(read(target.resolve('result.json')) == result && sha(target.resolve(archive.fileName)) == result.sha256,
                                '相同目标已有不同或无法核实的制品')
                    } else Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE)
                }
            }
            return result
        } finally {
            if (Files.exists(stage)) stage.toFile().deleteDir()
        }
    }

    /** 在私有快照上先核对独立整包摘要，再逐项检查路径、类型、清单和内容。 */
    static Map unpack(Path source, String trusted, Path temp) {
        check(trusted ==~ /[0-9a-f]{64}/, 'REUSE 缺少有效的独立 SHA-256')
        Path archive = temp.resolve('source.tar.gz')
        copy(source, archive)
        check(sha(archive) == trusted, 'REUSE 整包摘要不匹配')
        Path root = Files.createDirectory(temp.resolve('standard'))
        String stem = null
        Set names = [], folded = []
        Map<String,String> spellings = [:]
        long limit = Files.getFileStore(temp).usableSpace
        Files.newInputStream(archive).withCloseable { raw ->
            new TarArchiveInputStream(new GZIPInputStream(new BufferedInputStream(raw))).withCloseable { tar ->
                TarArchiveEntry e
                while ((e = tar.nextEntry) != null) {
                    String path = relative(e.name.replaceFirst('/$', ''))
                    def parts = path.split('/', 2)
                    if (stem == null) stem = parts[0]
                    String prefix = ''
                    path.tokenize('/').each { part ->
                        prefix = prefix ? prefix + '/' + part : part
                        String previous = spellings.putIfAbsent(prefix.toLowerCase(Locale.ROOT), prefix)
                        check(previous == null || previous == prefix, '归档目录大小写冲突')
                    }
                    check(parts[0] == stem && folded.add(path.toLowerCase(Locale.ROOT)) && folded.size() <= 100000 &&
                            !e.isSparse() && !e.isLink() && !e.isSymbolicLink(), '归档根、条目类型或文件名冲突')
                    if (e.isDirectory()) {
                        check(e.linkFlag == (byte)53 && e.size == 0, '归档目录类型无效')
                        continue
                    }
                    check(e.linkFlag in [(byte)0, (byte)48] && parts.size() == 2 && e.size >= 0 && e.size <= limit, '归档条目无效或可用磁盘不足')
                    limit -= e.size
                    String n = parts[1]
                    names.add(n)
                    Path f = root.resolve(n)
                    Files.createDirectories(f.parent)
                    Files.newOutputStream(f, StandardOpenOption.CREATE_NEW).withCloseable { check(tar.transferTo(it) == e.size, '归档截断') }
                }
            }
        }
        def m = read(root.resolve('manifest.json'))
        check(m.schema == 1 && m.kind == 'standard' && name(m) == stem && m.files instanceof Map, 'REUSE 需要支持的标准应用包')
        check(!m.files.containsKey('manifest.json') && !m.files.containsKey('SHA256SUMS') && names == (m.files.keySet() + ['manifest.json','SHA256SUMS']).toSet(), '清单与实际文件集合不符')
        def actual = inventory(root, names - 'SHA256SUMS')
        check(actual.findAll { k,v -> k != 'manifest.json' } == m.files, '清单中的文件大小或摘要不符')
        String sums = actual.collect { k,v -> "${v.sha256}  ${k}\n" }.join('')
        check(Files.size(root.resolve('SHA256SUMS')) == sums.getBytes('UTF-8').length && Files.readString(root.resolve('SHA256SUMS')) == sums,
                'SHA256SUMS 与实际载荷不同')
        return [root:root, manifest:m, sha256:trusted]
    }
}
