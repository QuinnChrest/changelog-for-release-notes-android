package com.yourversionnumber.changelog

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
 * The token, sealed with an AES key that lives in the Android Keystore and
 * never leaves it. Only the sealed bytes are kept in the app's preferences.
 * The token is never logged.
 */
class TokenStore(context: Context) {
    private val prefs = context.getSharedPreferences("token", Context.MODE_PRIVATE)

    // These preferences and the account cache can reach disk separately.
    // Authenticate both selectors with the ciphertext so a torn sign-in
    // cannot authorize the wrong worker, even after process death.
    private fun binding(server: String, account: String?) =
        ("${server.length}:$server:" + (account ?: "")).toByteArray(Charsets.UTF_8)

    fun read(server: String, account: String?): String? {
        val sealed = prefs.getString(SEALED, null) ?: return null
        val iv = prefs.getString(IV, null) ?: return null
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            // Earlier installs have an unbound item until the next sign-in.
            if (prefs.getBoolean(BOUND, false)) cipher.updateAAD(binding(server, account))
            cipher.doFinal(Base64.decode(sealed, Base64.NO_WRAP)).toString(Charsets.UTF_8)
        }.getOrNull()
    }

    fun write(token: String, server: String, account: String?) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(binding(server, account))
        val sealed = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putBoolean(BOUND, true)
            .putString(SEALED, Base64.encodeToString(sealed, Base64.NO_WRAP))
            .putString(IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val BOUND = "bound"
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "release-notes-token"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val SEALED = "sealed"
        const val IV = "iv"
    }
}
