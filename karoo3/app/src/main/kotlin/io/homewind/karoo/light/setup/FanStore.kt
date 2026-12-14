package io.homewind.karoo.light.setup

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.homewind.karoo.light.LightLog
import io.homewind.karoo.light.fan.FAN_SLOTS
import io.homewind.karoo.light.fan.FanBrand
import io.homewind.karoo.light.fan.FanConfig
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The fans of Homewind Light: the brand and up to four slots (slot index = stored index, no
 * compaction), in app-private preferences. Per fan what Homewind stores: name, model, IP, id
 * (Xiaomi device id or Dyson serial), Dyson product type, on/off, and the key (miIO token or
 * Dyson credential). The key is encrypted with an AES-GCM key that lives in the Android
 * Keystore and never leaves it; it is never logged.
 *
 * A key that cannot be decrypted (Keystore key lost) comes back empty: the fan is shown in the
 * setup but not driven until it is added again.
 */
object FanStore {
    data class Stored(val brand: FanBrand, val fans: List<FanConfig?>) {
        /** Slots with a fan that is switched on and has a key. */
        val driven: Set<Int> get() = fans.indices.filter { fans[it]?.let { f -> f.enabled && f.key.isNotEmpty() } == true }.toSet()
    }

    private const val FILE = "homewind_light_fans"
    private const val KEY_BRAND = "brand"
    private const val ALIAS = "homewind_light_fans"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12

    @Synchronized
    fun load(context: Context): Stored {
        val p = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val brand = FanBrand.fromId(p.getString(KEY_BRAND, null)) ?: FanBrand.XIAOMI
        val fans = List(FAN_SLOTS) { i ->
            if (!p.getBoolean("fan${i}_used", false)) return@List null
            FanConfig(
                name = p.getString("fan${i}_name", null).orEmpty(),
                model = p.getString("fan${i}_model", null).orEmpty(),
                ip = p.getString("fan${i}_ip", null).orEmpty(),
                key = decrypt(p.getString("fan${i}_key", null)).orEmpty(),
                id = p.getString("fan${i}_id", null).orEmpty(),
                type = p.getString("fan${i}_type", null).orEmpty(),
                enabled = p.getBoolean("fan${i}_enabled", true),
            )
        }
        return Stored(brand, fans)
    }

    /** Name and on/off of a set-up fan, for lists; holds no key. */
    data class Entry(val name: String, val model: String, val enabled: Boolean) {
        val label: String get() = name.ifEmpty { model.ifEmpty { "Fan" } }
    }

    /** The fans by slot (null = free) with the brand; reads no keys, so it is cheap enough for a screen. */
    @Synchronized
    fun entries(context: Context): Pair<FanBrand, List<Entry?>> {
        val p = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val brand = FanBrand.fromId(p.getString(KEY_BRAND, null)) ?: FanBrand.XIAOMI
        return brand to List(FAN_SLOTS) { i ->
            if (!p.getBoolean("fan${i}_used", false)) null
            else Entry(p.getString("fan${i}_name", null).orEmpty(), p.getString("fan${i}_model", null).orEmpty(), p.getBoolean("fan${i}_enabled", true))
        }
    }

    /** How many fans are set up and switched on; reads no keys. */
    @Synchronized
    fun fanCount(context: Context): Int {
        val p = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return (0 until FAN_SLOTS).count { p.getBoolean("fan${it}_used", false) && p.getBoolean("fan${it}_enabled", true) }
    }

    /** Brand and list in one commit. False when a key could not be encrypted or the write failed; nothing is changed then. */
    @Synchronized
    fun save(context: Context, brand: FanBrand, fans: List<FanConfig?>): Boolean {
        val e = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().clear()
        e.putString(KEY_BRAND, brand.id)
        for (i in 0 until FAN_SLOTS) {
            val f = fans.getOrNull(i) ?: continue
            val key = encrypt(f.key) ?: return false
            e.putBoolean("fan${i}_used", true)
                .putString("fan${i}_name", f.name)
                .putString("fan${i}_model", f.model)
                .putString("fan${i}_ip", f.ip)
                .putString("fan${i}_key", key)
                .putString("fan${i}_id", f.id)
                .putString("fan${i}_type", f.type)
                .putBoolean("fan${i}_enabled", f.enabled)
        }
        return e.commit()
    }

    /**
     * A fan was found at a new address. [key]: the key of the fan that was found; the address is
     * only written while the slot still holds that fan (the list may have been saved meanwhile).
     */
    @Synchronized
    fun setIp(context: Context, slot: Int, ip: String, key: String?) {
        val p = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (slot !in 0 until FAN_SLOTS || !p.getBoolean("fan${slot}_used", false)) return
        if (key == null || decrypt(p.getString("fan${slot}_key", null)) != key) return
        p.edit().putString("fan${slot}_ip", ip).apply()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    /** Base64 of IV + ciphertext; null on failure. */
    private fun encrypt(plain: String): String? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        Base64.encodeToString(cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    } catch (e: Exception) {
        LightLog.d("fan key could not be encrypted: ${e.javaClass.simpleName}")
        null
    }

    private fun decrypt(stored: String?): String? {
        if (stored.isNullOrEmpty()) return null
        return try {
            val raw = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, IV_BYTES))
            }
            String(cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: Exception) {
            LightLog.d("fan key could not be decrypted: ${e.javaClass.simpleName}")
            null
        }
    }
}
