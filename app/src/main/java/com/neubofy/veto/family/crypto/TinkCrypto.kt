/*
 * Tink 加密组件（Apache-2.0, Google LLC）在 FamilyGuard 中的受控接入。
 *
 * 定位：只作为「证据包二次加密」与「密钥派生」的补充，绝不替换既有的
 *       Ed25519 身份签名（FCMD1 信封）与 AES-256-GCM mediaKey 体系，
 *       以保证旧设备与既有协议继续兼容。
 *
 * 本类不引用任何 Android 类，AesGcmJce / Hkdf 均可在纯 JVM 单测中验证。
 */
package com.neubofy.veto.family.crypto

import com.google.crypto.tink.subtle.AesGcmJce
import com.google.crypto.tink.subtle.Hkdf

object TinkCrypto {
    private const val HMAC_SHA256 = "HmacSHA256"
    private const val DERIVED_KEY_BYTES = 32

    /**
     * 用 HKDF-SHA256 从主密钥派生用途隔离的子密钥。
     * 同一 mediaKey 在「中继 AES」与「证据 Tink AES」两个域下得到不同密钥，
     * 避免跨协议重放。
     */
    fun deriveKey(masterKeyB64: String, info: String): ByteArray =
        Hkdf.computeHkdf(
            HMAC_SHA256,
            CryptoBox.unb64(masterKeyB64),
            /* salt = */ null,
            info.toByteArray(Charsets.UTF_8),
            DERIVED_KEY_BYTES
        )

    /** 证据包加密：返回 base64(iv):base64(cipher)，与项目既有打包格式保持一致。 */
    fun encrypt(masterKeyB64: String, plain: ByteArray, info: String = "FG_EVIDENCE_TINK_V1"): String {
        val key = deriveKey(masterKeyB64, info)
        val aead = AesGcmJce(key)
        // Tink 的 AesGcmJce 把 AAD 一并纳入认证；这里用 info 作为 AAD 绑定用途
        val sealed = aead.encrypt(plain, info.toByteArray(Charsets.UTF_8))
        return CryptoBox.b64(sealed)
    }

    fun decrypt(masterKeyB64: String, packed: String, info: String = "FG_EVIDENCE_TINK_V1"): ByteArray {
        val key = deriveKey(masterKeyB64, info)
        val aead = AesGcmJce(key)
        return aead.decrypt(CryptoBox.unb64(packed), info.toByteArray(Charsets.UTF_8))
    }
}
