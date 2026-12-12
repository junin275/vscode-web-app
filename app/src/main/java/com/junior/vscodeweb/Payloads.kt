package com.junior.vscodeweb

import android.system.Os
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/** Download de payloads + extracao tar.gz (utilitarios da fase 2). */
object Payloads {

    fun latestTag(repo: String, stripPrefix: String): String {
        val conn = (URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection).apply {
            connectTimeout = 30000
            readTimeout = 30000
            setRequestProperty("User-Agent", "vscode-web-app")
        }
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        val tag = JSONObject(body).optString("tag_name", "")
        return tag.removePrefix(stripPrefix)
    }

    /** Baixa [url] para [dest]; onProgress recebe 0..100 (-1 se tamanho desconhecido). */
    fun download(url: String, dest: File, onProgress: (Int) -> Unit) {
        dest.parentFile?.mkdirs()
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 60000
            readTimeout = 120000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "vscode-web-app")
        }
        val total = conn.contentLengthLong // -1 se desconhecido
        conn.inputStream.use { input ->
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(256 * 1024)
                var done = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (total > 0) onProgress(((done * 100) / total).toInt()) else onProgress(-1)
                }
                out.flush()
            }
        }
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray): Boolean {
        var read = 0
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n < 0) return false
            read += n
        }
        return true
    }

    private fun skipFully(input: java.io.InputStream, count: Long) {
        var remaining = count
        val buf = ByteArray(8192)
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n < 0) return
            remaining -= n
        }
    }

    /**
     * Extrai tar.gz para [dest]. Se [stripFirst], remove o primeiro componente do caminho.
     * Trata diretorios (5), symlinks (2), hardlinks (1) e GNU longname (L) de forma basica.
     */
    fun extractTarGz(src: File, dest: File, stripFirst: Boolean) {
        dest.mkdirs()
        val destCanon = dest.canonicalPath
        GZIPInputStream(BufferedInputStream(FileInputStream(src))).use { gz ->
            val header = ByteArray(512)
            var longName: String? = null
            while (true) {
                if (!readFully(gz, header)) return
                var allZero = true
                for (b in header) if (b.toInt() != 0) { allZero = false; break }
                if (allZero) continue
                var name = String(header, 0, 100, Charsets.UTF_8).trim('\u0000')
                val modeStr = String(header, 100, 8, Charsets.UTF_8).trim().trim('\u0000')
                val sizeStr = String(header, 124, 12, Charsets.UTF_8).trim().trim('\u0000')
                val size = sizeStr.toLongOrNull(8) ?: 0L
                val mode = modeStr.toIntOrNull(8) ?: 0
                val type = header[156].toInt().toChar()
                val linkname = String(header, 157, 100, Charsets.UTF_8).trim('\u0000')
                val padding = (512L - (size % 512)) % 512

                if (type == 'L') {
                    val data = ByteArray(size.toInt())
                    if (size > 0) {
                        var r = 0
                        while (r < data.size) {
                            val nn = gz.read(data, r, data.size - r)
                            if (nn < 0) break
                            r += nn
                        }
                    }
                    longName = String(data, Charsets.UTF_8).trim('\u0000')
                    if (padding > 0) skipFully(gz, padding)
                    continue
                }

                if (longName != null) { name = longName; longName = null }
                var rel = name
                while (rel.startsWith("./")) rel = rel.substring(2)
                if (stripFirst) {
                    val idx = rel.indexOf('/')
                    rel = if (idx >= 0) rel.substring(idx + 1) else ""
                }
                if (rel.isEmpty()) {
                    if (size > 0) skipFully(gz, size)
                    if (padding > 0) skipFully(gz, padding)
                    continue
                }
                val out = File(dest, rel)
                if (!out.canonicalPath.startsWith(destCanon)) { // anti zip-slip
                    if (size > 0) skipFully(gz, size)
                    if (padding > 0) skipFully(gz, padding)
                    continue
                }
                when (type) {
                    '5' -> out.mkdirs()
                    '2' -> try {
                        out.parentFile?.mkdirs()
                        if (out.exists() || java.nio.file.Files.isSymbolicLink(out.toPath())) out.delete()
                        Os.symlink(linkname, out.absolutePath)
                    } catch (e: Exception) { /* ignora */ }
                    '1' -> try {
                        out.parentFile?.mkdirs()
                        var targetRel = linkname
                        while (targetRel.startsWith("./")) targetRel = targetRel.substring(2)
                        if (stripFirst) {
                            val idx = targetRel.indexOf('/')
                            if (idx >= 0) targetRel = targetRel.substring(idx + 1)
                        }
                        val target = File(dest, targetRel)
                        if (target.exists()) {
                            if (out.exists()) out.delete()
                            Os.link(target.absolutePath, out.absolutePath)
                        }
                    } catch (e: Exception) { /* ignora */ }
                    else -> {
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { fo ->
                            var remaining = size
                            val buf = ByteArray(8192)
                            while (remaining > 0) {
                                val nn = gz.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                                if (nn < 0) break
                                fo.write(buf, 0, nn)
                                remaining -= nn
                            }
                        }
                        if (mode > 0) try { Os.chmod(out.absolutePath, mode and 0xFFF) } catch (e: Exception) { }
                    }
                }
                if (type != '2' && type != '1' && type != '5' && size > 0) {
                    // dados ja consumidos acima para arquivos regulares
                }
                if (padding > 0) skipFully(gz, padding)
            }
        }
    }
}
