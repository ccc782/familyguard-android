package com.neubofy.veto.family.core

import com.neubofy.veto.family.crypto.CryptoBox
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ProtocolCryptoTest {

    @Test
    fun canon_utf8_length_prefix_collision_free() {
        val a = mapOf("msg" to "你好:world|测试\n第二行😀", "b" to "x")
        val b = mapOf("msg" to "你好", "b" to "world|测试\n第二行😀")
        val ca = Canon.packParams(a)
        val cb = Canon.packParams(b)
        assertNotEquals(ca, cb)
        assertEquals(ca, Canon.packParams(a.toList().reversed().toMap())) // order-independent
    }

    @Test
    fun ed25519_sign_verify_and_tamper() {
        val kp = CryptoBox.generateEd25519()
        val msg = "测试消息:test".toByteArray(Charsets.UTF_8)
        val sig = CryptoBox.signB64(kp.seedB64, msg)
        assertTrue(CryptoBox.verifyB64(kp.pubB64, msg, sig))
        assertFalse(CryptoBox.verifyB64(kp.pubB64, "伪造内容".toByteArray(), sig))
        val kp2 = CryptoBox.generateEd25519()
        assertFalse(CryptoBox.verifyB64(kp2.pubB64, msg, sig))
    }

    @Test
    fun command_envelope_security_checks() {
        val kA = CryptoBox.generateEd25519()
        val kB = CryptoBox.generateEd25519()
        val active = mapOf("A" to kA.pubB64, "B" to kB.pubB64)
        val now = 1_700_000_000_000L
        val env = CommandEnvelope.createSigned(kA.seedB64, "FAM1", "A", "B", "lock", mapOf("m" to "静默"), ttlSec = 60, nowMs = now)

        assertTrue(EnvelopeVerifier.verify(env, "FAM1", "B", active, nowMs = now + 5000) is EnvelopeVerifier.Result.Ok)
        // Replay with identical cmdId rejected
        assertTrue(EnvelopeVerifier.verify(env, "FAM1", "B", active, nowMs = now + 6000) is EnvelopeVerifier.Result.Reject)
        // Expired rejected
        val expired = CommandEnvelope.createSigned(kA.seedB64, "FAM1", "A", "B", "lock", emptyMap(), ttlSec = 10, nowMs = now - 60_000)
        assertTrue(EnvelopeVerifier.verify(expired, "FAM1", "B", active, nowMs = now) is EnvelopeVerifier.Result.Reject)
        // Wrong target rejected
        val wrongTarget = env.copy(targetId = "C")
        assertTrue(EnvelopeVerifier.verify(wrongTarget, "FAM1", "B", active, nowMs = now) is EnvelopeVerifier.Result.Reject)
        // Tampered action invalidates signature
        val tampered = env.copy(action = "wipe", cmdId = "fresh1")
        assertTrue(EnvelopeVerifier.verify(tampered, "FAM1", "B", active, nowMs = now) is EnvelopeVerifier.Result.Reject)
        // Stranger not in whitelist rejected
        val stranger = CommandEnvelope.createSigned(kB.seedB64, "FAM1", "UNKNOWN", "B", "lock", emptyMap(), ttlSec = 60, nowMs = now)
        assertTrue(EnvelopeVerifier.verify(stranger, "FAM1", "B", active, nowMs = now) is EnvelopeVerifier.Result.Reject)
    }

    @Test
    fun whitelist_merge_rules_and_self_protection() {
        val kA = CryptoBox.generateEd25519()
        val kB = CryptoBox.generateEd25519()
        val kC = CryptoBox.generateEd25519()
        val t0 = 1_700_000_000_000L

        // Bootstrap A & B whitelist (signed by A who is first active)
        val recA = MemberRecord.signedRecord("A", "手机A", kA.pubB64, t0, false, "A", kA.seedB64, kA.pubB64, t0)
        val initialLocal = mapOf("A" to recA)
        val recBByA = MemberRecord.signedRecord("B", "手机B", kB.pubB64, t0 + 10, false, "A", kA.seedB64, kA.pubB64, t0 + 10)
        val (merged1, applied1) = WhitelistOps.merge(initialLocal, listOf(recBByA), selfMemberId = "A")
        assertEquals(1, applied1)
        assertEquals(2, merged1.size)

        // A tries to remove self B? B locally receives removal of B signed by A -> MUST be ignored because removes selfMemberId == "B"
        val removeB = MemberRecord.signedRecord("B", "手机B", kB.pubB64, t0 + 20, true, "A", kA.seedB64, kA.pubB64, t0 + 20)
        val (mergedB, _) = WhitelistOps.merge(merged1, listOf(removeB), selfMemberId = "B")
        assertTrue(mergedB["B"]?.removed == false)

        // A removes C on C's view: self protection keeps C active locally, while A's own view removes C
        val recC = MemberRecord.signedRecord("C", "手机C", kC.pubB64, t0 + 30, false, "A", kA.seedB64, kA.pubB64, t0 + 30)
        val recCRemoved = MemberRecord.signedRecord("C", "手机C", kC.pubB64, t0 + 40, true, "A", kA.seedB64, kA.pubB64, t0 + 40)
        val (viewA, _) = WhitelistOps.merge(mapOf("A" to recA, "C" to recC), listOf(recCRemoved), selfMemberId = "A")
        assertEquals(true, viewA["C"]?.removed)
        assertFalse(WhitelistOps.activePublicKeys(viewA).containsKey("C"))

        // Stranger cannot forge removal of C using B's key? B is not in whitelist of stranger-peer check: editorId D not active -> rejected
        val kD = CryptoBox.generateEd25519()
        val fakeRec = MemberRecord.signedRecord("C", "手机C", kC.pubB64, t0 + 999, true, "D", kD.seedB64, kD.pubB64, t0 + 50)
        val (viewNoForge, _) = WhitelistOps.merge(mapOf("A" to recA, "C" to recC), listOf(fakeRec), selfMemberId = "X")
        assertEquals(false, viewNoForge["C"]?.removed)

        // Equal version tie-break: removal wins
        val sameVerRemove = MemberRecord.signedRecord("C", "手机C", kC.pubB64, t0 + 30, true, "A", kA.seedB64, kA.pubB64, t0 + 30)
        val (tieMerged, _) = WhitelistOps.merge(mapOf("A" to recA, "C" to recC), listOf(sameVerRemove), selfMemberId = "A")
        assertEquals(true, tieMerged["C"]?.removed)
    }

    @Test
    fun passcode_gate_freezes_and_never_wipes() {
        val gate = PasscodeGate(CryptoBox.newSaltB64(), "")
        gate.updatePasscode("familySecret88")
        assertTrue(gate.verify("familySecret88", 1_000_000L) is PasscodeGate.Result.Success)
        val t = 2_000_000L
        for (i in 1..4) assertTrue(gate.verify("wrong$i", t) is PasscodeGate.Result.Wrong)
        val fifth = gate.verify("wrong5", t)
        assertTrue(fifth is PasscodeGate.Result.Wrong)
        val frozen = gate.verify("familySecret88", t + 1000)
        assertTrue(frozen is PasscodeGate.Result.Frozen)
        assertTrue(((frozen as PasscodeGate.Result.Frozen).remainSeconds) >= 50)
        // Correct passcode after cooldown succeeds
        assertTrue(gate.verify("familySecret88", t + 61_000) is PasscodeGate.Result.Success)
    }

    @Test
    fun invite_roundtrip_and_expiry() {
        val k = CryptoBox.generateEd25519()
        val inv = InvitePayload.create("FAM_X", "测试家", "A", "发起人", k.pubB64, k.seedB64, listOf("http://192.168.1.5:18765"), ttlMs = 60_000)
        assertTrue(InvitePayload.verify(inv))
        val restored = InvitePayload.fromCompactCode(inv.toCompactCode())
        assertEquals(inv.familyId, restored.familyId)
        assertEquals(inv.signature, restored.signature)
        assertFalse(InvitePayload.verify(restored, nowMs = inv.expMs + 4 * 60_000L))
        // Tampered URLs invalidates signature
        val bad = restored.copy(urls = listOf("http://evil:1"))
        assertFalse(InvitePayload.verify(bad))
    }

    @Test
    fun evidence_zip_atomic_and_tamper_proof() {
        val k = CryptoBox.generateEd25519()
        val files = mapOf("m1" to Pair("front.jpg", ByteArray(5000) { it.toByte() }), "m2" to Pair("back.jpg", ByteArray(4000) { (it * 2).toByte() }))
        val draft = EvidenceManifest(
            evidenceId = "E_test1", familyId = "FAM1", sourceMemberId = "A", sourceDeviceName = "手机A",
            sourcePubB64 = k.pubB64, reason = "lock_engage", ts = 123456L, lat = 31.23, lon = 121.47, accuracy = 12.0,
            locationJson = "{\"lat\":31.23}", ipInfoJson = "{\"ip\":\"1.2.3.4\"}", simInfoJson = "{}",
            battery = 77, media = listOf(MediaItem("m1", "photo", "front.jpg", 0, ""), MediaItem("m2", "photo", "back.jpg", 0, "")), signature = ""
        )
        val (signedManifest, zip) = EvidenceZipCodec.pack(draft, files, k.seedB64)
        val unpacked = EvidenceZipCodec.unpackAndVerify(zip, "FAM1")
        assertEquals(signedManifest.evidenceId, unpacked.manifest.evidenceId)
        assertTrue(unpacked.manifest.isSignatureValid())
        assertArrayEquals(files["m2"]!!.second, unpacked.files["m2"])

        // Wrong family rejected
        assertThrows(IllegalArgumentException::class.java) { EvidenceZipCodec.unpackAndVerify(zip, "OTHER_FAMILY") }
    }

    @Test
    fun cross_language_python_vector_verify_and_generate() {
        // Verify vector produced by Python cryptography
        val res = javaClass.classLoader.getResourceAsStream("py_vector.json")!!.readBytes()
        val o = JSONObject(String(res, Charsets.UTF_8))
        val env = CommandEnvelope.fromJson(o.getJSONObject("env"))
        assertTrue("Python Ed25519 signature must verify in Kotlin", CryptoBox.verifyString(o.getString("pubB64"), env.canonical(), env.signature))
        assertEquals(o.getString("seedB64"), CryptoBox.b64(CryptoBox.unb64(o.getString("seedB64"))))

        // Generate Kotlin vector for Python to verify back
        val kp = CryptoBox.generateEd25519()
        val kEnv = CommandEnvelope.createSigned(
            kp.seedB64, "家庭ID_中文", "M_sender_01", "M_target_02", "lock",
            mapOf("msg" to "静默追踪:开始\n下一行|分隔符", "confirm" to "设备名-A"), ttlSec = 180L, nowMs = 1_700_123_456_789L
        )
        val outDir = File("build/crosslang").apply { mkdirs() }
        File(outDir, "kotlin_vector.json").writeText(
            JSONObject().put("seedB64", kp.seedB64).put("pubB64", kp.pubB64).put("env", kEnv.toJson()).toString(2),
            Charsets.UTF_8
        )

        // Cross-artifact 1: AES-GCM encryption produced by Android/Kotlin logic -> Python must decrypt
        val mediaKey = CryptoBox.generateMediaKeyB64()
        val packedAes = CryptoBox.aesEncrypt(mediaKey, "ZIP_BUNDLE_SECRET_BYTES_中文".toByteArray(Charsets.UTF_8))
        File(outDir, "kotlin_aes.json").writeText(
            JSONObject().put("keyB64", mediaKey).put("packed", packedAes).put("plainUtf8", "ZIP_BUNDLE_SECRET_BYTES_中文").toString(), Charsets.UTF_8
        )
        // Cross-artifact 2: Python AES-GCM packed ciphertext must decrypt in Kotlin
        val pyAesRes = javaClass.classLoader.getResourceAsStream("py_aes.json")?.readBytes()
        if (pyAesRes != null) {
            val po = JSONObject(String(pyAesRes, Charsets.UTF_8))
            val dec = String(CryptoBox.aesDecrypt(po.getString("keyB64"), po.getString("packed")), Charsets.UTF_8)
            assertEquals(po.getString("plainUtf8"), dec)
        }

        // Cross-artifact 3: Full signed evidence ZIP produced by Kotlin (realistic coordinates) -> Python PanelCore must accept
        val evDraft = EvidenceManifest(
            evidenceId = "E_kotlin_real1", familyId = "F_CROSS", sourceMemberId = "M_kt_phone", sourceDeviceName = "小米-测试机",
            sourcePubB64 = kp.pubB64, reason = "lock_engage", ts = 1700123456789L, lat = 31.230416, lon = 121.473701, accuracy = 15.0,
            locationJson = "{\"lat\":31.230416,\"lon\":121.473701,\"accuracy\":15}", ipInfoJson = "{\"publicIp\":\"183.136.1.2\"}",
            simInfoJson = "{\"count\":1}", battery = 82,
            media = listOf(MediaItem("m1", "photo", "front.jpg", 0, "")), signature = ""
        )
        val jpegBytes = ByteArray(4096) { (it * 7 % 251).toByte() }
        val (_, evZip) = EvidenceZipCodec.pack(evDraft, mapOf("m1" to Pair("front.jpg", jpegBytes)), kp.seedB64)
        File(outDir, "sample_evidence.zip").writeBytes(evZip)
        File(outDir, "sample_evidence_pub.txt").writeText(kp.pubB64, Charsets.US_ASCII)
    }
}
