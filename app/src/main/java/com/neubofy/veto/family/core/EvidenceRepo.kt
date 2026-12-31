package com.neubofy.veto.family.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class EvidenceRepo(private val ctx: Context, private val store: FamilyStore) {
    private val rootDir: File get() = File(ctx.filesDir, "evidence").apply { mkdirs() }
    private val bundleLock = Any()
    private val lastServerUpload = HashMap<String, Long>()

    fun listKnownIds(): Set<String> =
        rootDir.listFiles()?.filter { it.isDirectory && File(it, "manifest.json").exists() }?.map { it.name }?.toSet() ?: emptySet()

    fun listManifests(limit: Int = 100): List<EvidenceManifest> {
        val dirs = rootDir.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        val out = ArrayList<EvidenceManifest>()
        for (d in dirs) {
            try {
                val f = File(d, "manifest.json")
                if (f.exists()) out.add(EvidenceManifest.fromJson(JSONObject(f.readText(Charsets.UTF_8))))
            } catch (_: Exception) {}
        }
        return out.sortedByDescending { it.ts }.take(limit)
    }

    fun findDir(evidenceId: String): File? {
        if (!evidenceId.matches(Regex("^[A-Za-z0-9_-]{1,64}$"))) return null
        val d = File(rootDir, evidenceId)
        return if (d.isDirectory && File(d, "manifest.json").exists()) d else null
    }

    fun getZipBundle(evidenceId: String): ByteArray? {
        val d = findDir(evidenceId) ?: return null
        val z = File(d, "bundle.zip")
        if (z.exists() && z.length() < 45L * 1024 * 1024) return z.readBytes()
        return try {
            val m = EvidenceManifest.fromJson(JSONObject(File(d, "manifest.json").readText()))
            EvidenceZipCodec.packFromDir(m, d)
        } catch (_: Exception) { null }
    }

    fun getMediaFile(evidenceId: String, mediaId: String): File? {
        val d = findDir(evidenceId) ?: return null
        if (!mediaId.matches(Regex("^[A-Za-z0-9_-]{1,64}$"))) return null
        return d.listFiles()?.firstOrNull { it.isFile && it.name.startsWith(mediaId + "__") }
    }

    @Volatile private var onNewEvidenceCallback: ((EvidenceManifest, Boolean) -> Unit)? = null
    fun setOnNewEvidenceListener(cb: ((EvidenceManifest, Boolean) -> Unit)?) { onNewEvidenceCallback = cb }

    /** Save and verify incoming zip bundle. Returns evidenceId or null. */
    fun acceptZipBundle(zipBytes: ByteArray, notifyOnLocalDevice: Boolean = true): String? {
        return try {
            val unpacked = EvidenceZipCodec.unpackAndVerify(zipBytes, store.familyId().ifBlank { null })
            val m = unpacked.manifest
            // Source public key must belong to active whitelist member (or be self)
            val expectedPub = if (m.sourceMemberId == store.myMemberId()) store.pubKey() else store.activePublicKeys()[m.sourceMemberId]
            if (expectedPub != null && expectedPub != m.sourcePubB64) return null

            val existed = findDir(m.evidenceId) != null
            val d = EvidenceZipCodec.writeToDir(unpacked, rootDir)
            File(d, "bundle.zip").writeBytes(zipBytes)
            // Immediately refresh member card location/status from latest evidence
            val info = store.liveInfo[m.sourceMemberId] ?: PeerLiveInfo(m.sourceMemberId, m.sourceDeviceName)
            info.deviceName = m.sourceDeviceName
            info.lastSeenMs = System.currentTimeMillis()
            info.battery = m.battery
            info.lat = m.lat ?: info.lat; info.lon = m.lon ?: info.lon; info.accuracy = m.accuracy ?: info.accuracy
            store.updateLiveInfo(info)
            onNewEvidenceCallback?.invoke(m, notifyOnLocalDevice && !existed)
            pruneOld()
            m.evidenceId
        } catch (e: Exception) {
            null
        }
    }

    fun saveLocalBundle(manifest: EvidenceManifest, filesMap: Map<String, Pair<String, ByteArray>>): Pair<File, ByteArray> {
        val (m, zip) = EvidenceZipCodec.pack(manifest, filesMap, store.privateSeed())
        val d = EvidenceZipCodec.writeToDir(EvidenceZipCodec.Unpacked(m, filesMap.mapValues { it.value.second }), rootDir)
        File(d, "bundle.zip").writeBytes(zip)
        pruneOld()
        return Pair(d, zip)
    }

    private fun pruneOld() {
        val dirs = rootDir.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() } ?: return
        if (dirs.size > 600) {
            dirs.drop(600).forEach { it.deleteRecursively() }
        }
        // Clean items older than 45 days
        val cutoff = System.currentTimeMillis() - 45L * 24 * 3600 * 1000
        dirs.drop(400).forEach { if (it.lastModified() < cutoff) it.deleteRecursively() }
    }
}
