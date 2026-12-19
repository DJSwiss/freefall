package io.github.djswiss.freefall

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The user's choices: model, decision model, mode, and the API keys. Keys are
 * encrypted with a key that never leaves the Android Keystore; they go to the
 * brain as environment variables and nowhere else.
 */
class Settings(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("freefall", Context.MODE_PRIVATE)

    companion object {
        private const val ALIAS = "freefall-keys"

        /** Planner choices offered in the app; any provider:model spec also works. */
        val PROVIDERS = listOf(
            "openrouter:anthropic/claude-haiku-5.5",
            "anthropic:claude-sonnet-5-5",
            "anthropic:claude-haiku-5-5",
            "openai:gpt-6-luna",
            "gemini:gemini-3.1-flash-lite",
            "fake:demo",
        )

        /** vendor -> the environment variable the brain reads its key from (config.py). */
        val KEY_ENVS = linkedMapOf(
            "anthropic" to "ANTHROPIC_API_KEY",
            "openai" to "OPENAI_API_KEY",
            "openrouter" to "OPENROUTER_API_KEY",
            "gemini" to "GEMINI_API_KEY",
            "deepseek" to "DEEPSEEK_API_KEY",
            "vercel" to "AI_GATEWAY_API_KEY",
            "openai-compatible" to "OPENAI_COMPATIBLE_API_KEY",
        )
    }

    var provider: String
        get() = prefs.getString("provider", PROVIDERS[0])!!
        set(v) = prefs.edit().putString("provider", v.trim()).apply()

    /** The fast decision model for the safety check; "local" needs no key. */
    var decider: String
        get() = prefs.getString("decider", "local")!!
        set(v) = prefs.edit().putString("decider", v.trim().ifEmpty { "local" }).apply()

    /** dry-run (Probelauf), drive (Ausführen) or guide (Erklären). */
    var mode: String
        get() = prefs.getString("mode", "dry-run")!!
        set(v) = prefs.edit().putString("mode", v).apply()

    /** The owner token the brain proves on every session; new on every install. */
    val ownerToken: String
        get() = prefs.getString("owner", null) ?: Session.randomAlnum(48).also {
            prefs.edit().putString("owner", it).apply()
        }

    fun vendor(spec: String = provider): String = spec.substringBefore(':').trim().lowercase()

    fun key(vendor: String): String {
        val stored = prefs.getString("key_$vendor", null) ?: return ""
        return try { decrypt(stored) } catch (e: Exception) { "" }
    }

    fun setKey(vendor: String, value: String) {
        val v = value.trim()
        if (v.isEmpty()) prefs.edit().remove("key_$vendor").apply()
        else prefs.edit().putString("key_$vendor", encrypt(v)).apply()
    }

    fun hasKey(vendor: String) = prefs.contains("key_$vendor")

    /** What the brain gets as its environment (freefall_android.start). */
    fun brainEnv(): Map<String, String> {
        val env = mutableMapOf("FREEFALL_PROVIDER" to provider, "FREEFALL_DECIDER" to decider)
        for ((vendor, name) in KEY_ENVS) key(vendor).takeIf { it.isNotEmpty() }?.let { env[name] = it }
        return env
    }

    private fun secret(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, secret())
        val out = c.iv + c.doFinal(plain.toByteArray())
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        val raw = Base64.decode(stored, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, raw, 0, 12))
        return String(c.doFinal(raw, 12, raw.size - 12))
    }
}
