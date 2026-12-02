package io.github.mangi.eta.agent.mijia

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 米家 OAuth 令牌的静态加密（Keystore AES/GCM）。
 *
 * 与 provider / 豆包同一套口径：Keystore 密钥不可导出，AAD 绑定槽位名，防止
 * access/refresh 密文互换。旧版明文（无前缀）原样读取，下次保存时自动迁移为密文。
 * 加密失败直接抛错——令牌等同家庭设备控制权，不接受静默明文落盘。
 */
internal object MijiaSecretCipher {
    private const val PREFIX = "enc1."
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "eta_mijia_secret_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val MEMO_LIMIT = 32

    /** 解密 memo：避免每次 loadAuth 都走 Keystore；密文变化（刷新令牌）自然 miss。 */
    private val decryptMemo = ConcurrentHashMap<String, String>()

    fun isEncrypted(value: String): Boolean = value.startsWith(PREFIX)

    /** 退出登录时清掉解密 memo，避免已撤销的令牌继续留在进程内存里。 */
    fun clearMemo() {
        decryptMemo.clear()
    }

    fun encrypt(plain: String, slot: String): String {
        if (plain.isBlank()) return ""
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            cipher.updateAAD(slot.toByteArray(Charsets.UTF_8))
            val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            PREFIX + Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
        }.getOrElse { failure ->
            throw IllegalStateException("米家令牌加密失败，已拒绝明文落盘", failure)
        }
    }

    fun decrypt(value: String, slot: String): String {
        if (!value.startsWith(PREFIX)) return value
        decryptMemo[value]?.let { return it }
        val plain = runCatching {
            val payload = Base64.decode(value.substring(PREFIX.length), Base64.NO_WRAP)
            require(payload.size > GCM_IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(GCM_TAG_BITS, payload, 0, GCM_IV_BYTES),
            )
            cipher.updateAAD(slot.toByteArray(Charsets.UTF_8))
            cipher.doFinal(payload, GCM_IV_BYTES, payload.size - GCM_IV_BYTES).toString(Charsets.UTF_8)
        }.getOrDefault("")
        if (plain.isNotEmpty()) {
            if (decryptMemo.size >= MEMO_LIMIT) decryptMemo.clear()
            decryptMemo[value] = plain
        }
        return plain
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
            generateKey()
        }
    }
}
