package com.neubofy.veto.family.core

import com.neubofy.veto.family.crypto.CryptoBox
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Atomic evidence bundle:
 *  manifest.json  (self-signed by source device Ed25519 key)
 *  files/<mediaId>_<safeName>
 */
object EvidenceZipCodec {

    data class Unpacked(
        val manifest: EvidenceManifest,
        val files: Map<String, ByteArray> // key = mediaId
    )

    fun pack(
        manifestDraft: EvidenceManifest,
        fileBytes: Map<String, Pair<String, ByteArray>>, // mediaId -> (fileName, bytes)
        seedB64: String
    ): Pair<EvidenceManifest, ByteArray> {
        // Recompute media sizes and sha256 to guarantee consistency
        val fixedMedia = ArrayList<MediaItem>()
        manifestDraft.media.forEach { m ->
            val pair = fileBytes[m.mediaId]
            if (pair != null) {
                fixedMedia.add(m.copy(fileName = pair.first, size = pair.second.size.toLong(), sha256 = CryptoBox.sha256Hex(pair.second)))
            }
        }
        val unsigned = manifestDraft.copy(media = fixedMedia, signature = "")
        val manifest = unsigned.copy(signature = CryptoBox.signString(seedB64, unsigned.canonical()))

        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            val mj = manifest.toJson().toString().toByteArray(Charsets.UTF_8)
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(mj)
            z.closeEntry()
            fixedMedia.forEach { m ->
                val bytes = fileBytes[m.mediaId]?.second ?: return@forEach
                val safeName = sanitizeName(m.fileName)
                z.putNextEntry(ZipEntry("files/${m.mediaId}__$safeName"))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return Pair(manifest, bos.toByteArray())
    }

    fun unpackAndVerify(zipBytes: ByteArray, expectedFamilyId: String?): Unpacked {
        require(zipBytes.size <= 45 * 1024 * 1024) { "bundle too large" }
        var manifest: EvidenceManifest? = null
        val rawFiles = HashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { z ->
            var entry = z.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val n = z.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > 40L * 1024 * 1024) throw IllegalArgumentException("entry too large")
                        out.write(buf, 0, n)
                    }
                    if (name == "manifest.json") {
                        manifest = EvidenceManifest.fromJson(JSONObject(String(out.toByteArray(), Charsets.UTF_8)))
                    } else if (name.startsWith("files/")) {
                        val base = name.removePrefix("files/")
                        val mediaId = base.substringBefore("__")
                        if (isSafeToken(mediaId)) rawFiles[mediaId] = out.toByteArray()
                    }
                }
                z.closeEntry()
                entry = z.nextEntry
            }
        }
        val m = manifest ?: throw IllegalArgumentException("missing manifest.json")
        if (expectedFamilyId != null && m.familyId != expectedFamilyId) throw IllegalArgumentException("family mismatch")
        if (!m.isSignatureValid()) throw IllegalArgumentException("manifest signature invalid")
        for (mi in m.media) {
            val b = rawFiles[mi.mediaId] ?: throw IllegalArgumentException("missing media file ${mi.mediaId}")
            if (CryptoBox.sha256Hex(b) != mi.sha256) throw IllegalArgumentException("media hash mismatch ${mi.mediaId}")
        }
        return Unpacked(m, rawFiles)
    }

    fun writeToDir(unpacked: Unpacked, dir: File): File {
        val safeId = sanitizeName(unpacked.manifest.evidenceId)
        val outDir = File(dir, safeId)
        outDir.mkdirs()
        File(outDir, "manifest.json").writeText(unpacked.manifest.toJson().toString(), Charsets.UTF_8)
        unpacked.manifest.media.forEach { mi ->
            val bytes = unpacked.files[mi.mediaId] ?: return@forEach
            File(outDir, mi.mediaId + "__" + sanitizeName(mi.fileName)).writeBytes(bytes)
        }
        // Also keep exact zip for fast re-broadcast to peers
        return outDir
    }

    fun packFromDir(manifest: EvidenceManifest, dir: File): ByteArray {
        val map = HashMap<String, Pair<String, ByteArray>>()
        manifest.media.forEach { mi ->
            val f = File(dir, mi.mediaId + "__" + sanitizeName(mi.fileName))
            if (f.exists()) map[mi.mediaId] = Pair(mi.fileName, f.readBytes())
        }
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(manifest.toJson().toString().toByteArray(Charsets.UTF_8))
            z.closeEntry()
            manifest.media.forEach { mi ->
                val pair = map[mi.mediaId] ?: return@forEach
                z.putNextEntry(ZipEntry("files/${mi.mediaId}__${sanitizeName(pair.first)}"))
                z.write(pair.second)
                z.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    private fun isSafeToken(s: String): Boolean = s.matches(Regex("^[A-Za-z0-9_-]{1,64}$"))

    fun sanitizeName(s: String): String =
        s.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifBlank { "file" }
}
