package com.ggaag.filmbox.vault

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 私密空间指纹解锁：主密钥用 Android 密钥库里“必须指纹验证才能用”的 AES 密钥再包一层存起来。
 * 指纹通过 → 系统才允许解开 → 拿到主密钥解锁。新录入/删除指纹后系统会让包装密钥失效，需要用密码重新开启。
 */
object VaultBio {
    private const val ALIAS = "filmbox_vault_bio"
    private val strong = BiometricManager.Authenticators.BIOMETRIC_STRONG

    fun available(a: FragmentActivity) = Build.VERSION.SDK_INT >= 23 &&
        BiometricManager.from(a).canAuthenticate(strong) == BiometricManager.BIOMETRIC_SUCCESS

    fun enabled() = Build.VERSION.SDK_INT >= 23 && Vault.bioFile().exists()

    private fun ks() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun wrapKey(create: Boolean): SecretKey? {
        (ks().getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create || Build.VERSION.SDK_INT < 23) return null
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            .apply { if (Build.VERSION.SDK_INT >= 24) setInvalidatedByBiometricEnrollment(true) }
            .build())
        return g.generateKey()
    }

    fun disable() {
        Vault.bioFile().delete()
        runCatching { ks().deleteEntry(ALIAS) }
    }

    private fun prompt(a: FragmentActivity, title: String, cipher: Cipher, onOk: (Cipher) -> Unit, onFail: (String?) -> Unit) {
        val p = BiometricPrompt(a, ContextCompat.getMainExecutor(a), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) {
                val c = r.cryptoObject?.cipher
                if (c == null) onFail("验证失败") else onOk(c)
            }
            override fun onAuthenticationError(code: Int, msg: CharSequence) {
                val cancelled = code == BiometricPrompt.ERROR_NEGATIVE_BUTTON || code == BiometricPrompt.ERROR_USER_CANCELED || code == BiometricPrompt.ERROR_CANCELED
                onFail(if (cancelled) null else msg.toString())
            }
        })
        Vault.holdLock = true
        p.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle(title).setSubtitle("影匣 · 私密空间")
            .setNegativeButtonText("用密码").setAllowedAuthenticators(strong).build(), BiometricPrompt.CryptoObject(cipher))
    }

    /** 已用密码解锁的状态下开启 */
    fun enable(a: FragmentActivity, done: (Boolean, String?) -> Unit) {
        val master = Vault.keyOrNull() ?: return done(false, "请先解锁")
        try {
            disable()
            val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, wrapKey(true))
            prompt(a, "验证指纹以开启", c, { ok ->
                Vault.holdLock = false
                runCatching {
                    val ct = ok.doFinal(master)
                    Vault.bioFile().writeText(JSONObject().put("iv", Base64.encodeToString(ok.iv, Base64.NO_WRAP)).put("ct", Base64.encodeToString(ct, Base64.NO_WRAP)).toString())
                }.onSuccess { done(true, null) }.onFailure { disable(); done(false, it.message) }
            }, { Vault.holdLock = false; disable(); done(false, it) })
        } catch (e: Exception) { Vault.holdLock = false; disable(); done(false, e.message) }
    }

    fun unlock(a: FragmentActivity, done: (Boolean, String?) -> Unit) {
        try {
            val j = JSONObject(Vault.bioFile().readText())
            val iv = Base64.decode(j.getString("iv"), Base64.NO_WRAP); val ct = Base64.decode(j.getString("ct"), Base64.NO_WRAP)
            val k = wrapKey(false) ?: run { disable(); return done(false, "指纹信息已失效，请用密码解锁后重新开启") }
            val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, iv))
            prompt(a, "验证指纹解锁", c, { ok ->
                Vault.holdLock = false
                val master = runCatching { ok.doFinal(ct) }.getOrNull()
                if (master != null && Vault.unlockWithKey(master)) done(true, null) else done(false, "解锁失败，请用密码")
            }, { Vault.holdLock = false; done(false, it) })
        } catch (e: KeyPermanentlyInvalidatedException) {
            disable(); done(false, "指纹有变动，请用密码解锁后重新开启指纹")
        } catch (e: Exception) { done(false, e.message) }
    }
}
