package com.neubofy.veto.family.pair

import java.security.MessageDigest

/**
 * Pure JVM-testable policy for "面对面建群式" family pairing.
 * Three checks must all pass simultaneously (multi-channel: Wi-Fi / Bluetooth / hotspot can carry the handshake):
 * 1. Bluetooth link established (physical proximity proof)
 * 2. Face-to-face passcode entered identically on both sides
 * 3. Mutual device identity codes cross-verified (A filled B's code AND B filled A's code correctly)
 */
object FaceToFacePolicy {

    /** Derive a short human-friendly 8-char code (two groups of 4 separated by '-') from device ID + pubKey. */
    fun shortDeviceCode(androidId: String, pubKeyB64: String): String {
        val seed = (androidId + "|" + pubKeyB64).toByteArray(Charsets.UTF_8)
        val hex = sha256Hex(seed)
        // Alphabet without confusing 0/O/1/I
        val alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
        val sb = StringBuilder()
        for (i in 0 until 8) {
            val b = hex.substring(i * 2, i * 2 + 2).toInt(16)
            sb.append(alphabet[b % alphabet.length])
        }
        return sb.substring(0, 4) + "-" + sb.substring(4, 8)
    }

    fun normalizeCode(raw: String): String {
        return raw.uppercase().replace("-", "").replace(" ", "").replace("\n", "").replace("\t", "").trim()
    }

    /** Exact compare ignoring dashes/case/whitespace pasted from clipboard. */
    fun isCodeMatch(enteredCode: String, expectedCode: String): Boolean {
        val a = normalizeCode(enteredCode)
        val b = normalizeCode(expectedCode)
        return a.isNotEmpty() && a == b
    }

    fun passcodeValid(pass: String): Boolean {
        val p = pass.trim()
        return p.length in 4..16 && p.all { it.isLetterOrDigit() }
    }

    /**
     * Pure 3-factor evaluation for local side + peer handshake data.
     * @param localPass  local input passcode
     * @param peerPass  passcode sent by peer in handshake (only compared, never stored)
     * @param bluetoothLinked whether Bluetooth socket / verified Bluetooth proximity link is established
     * @param localEnteredPeerCode what user on THIS phone filled as "对方编号"
     * @param expectedPeerCode peer's true shortDeviceCode (sent by peer during handshake)
     * @param peerEnteredMyCode what user on PEER phone filled as "我的编号" (sent by peer)
     * @param myTrueCode this device's true shortDeviceCode
     */
    fun evaluate(
        localPass: String,
        peerPass: String,
        bluetoothLinked: Boolean,
        localEnteredPeerCode: String,
        expectedPeerCode: String,
        peerEnteredMyCode: String,
        myTrueCode: String
    ): Pair<Boolean, String> {
        if (!passcodeValid(localPass)) return Pair(false, "面对面口令需为 4–16 位字母或数字")
        if (localPass.trim() != peerPass.trim()) return Pair(false, "面对面口令不一致：两台手机请输同一个口令")
        if (!bluetoothLinked) return Pair(false, "差一步：蓝牙还没连上（请保持两台手机蓝牙开启并靠近）")
        val myOk = isCodeMatch(localEnteredPeerCode, expectedPeerCode)
        val peerOk = isCodeMatch(peerEnteredMyCode, myTrueCode)
        if (!myOk && !peerOk) return Pair(false, "双方填写的设备编号都没对上，请核对后重新复制粘贴")
        if (!myOk) return Pair(false, "本机填的「对方编号」不对，请用粘贴对方编号核对")
        if (!peerOk) return Pair(false, "对方填的「本机编号」不对，请让对方重新粘贴你的编号")
        return Pair(true, "三重核验通过（蓝牙近场已连接 + 口令一致 + 设备编号互核一致），已建立家庭连接！")
    }

    fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(md.size * 2)
        for (b in md) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }
}
