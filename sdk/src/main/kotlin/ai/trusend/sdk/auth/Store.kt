package ai.trusend.sdk.auth

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Persistent SDK values. An interface for tests without the Android Keystore. */
internal interface Store {
    fun get(key: String): String?

    /** `null` erases the value. A value that could not be written stays in memory only. */
    fun set(key: String, value: String?)
}

/**
 * One encrypted file per value, the key is in the Android Keystore and never leaves the device.
 *
 * @param directory inside `noBackupFilesDir`: the values go neither into a backup nor to another phone.
 */
internal class KeystoreStore(private val directory: File) : Store {
    /** A file that cannot be read (its key is gone, the file is damaged) is a value that is not there. */
    override fun get(key: String): String? {
        val file = File(directory, key)
        return try {
            if (!file.exists()) return null
            val data = file.readBytes()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, existingKey(), GCMParameterSpec(TAG_BITS, data, 0, IV_BYTES))
            String(cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES), Charsets.UTF_8)
        } catch (_: Exception) {
            file.delete()
            null
        }
    }

    /** Erasing is a plain delete: `logout` does it on the main thread, in the same step as the call. */
    override fun set(key: String, value: String?) {
        val file = File(directory, key)
        if (value == null) {
            file.delete()
            return
        }
        try {
            write(file, value)
        } catch (_: IOException) {
            // No space, for instance. The key is fine, and everything else that is stored needs it.
            file.delete()
        } catch (_: Exception) {
            // A damaged key would refuse forever: once more with a new one. What the old one protected is unreadable.
            try {
                keyStore().deleteEntry(ALIAS)
                write(file, value)
            } catch (_: Exception) {
                file.delete()
            }
        }
    }

    private fun write(file: File, value: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, existingKey() ?: newKey())
        val sealed = cipher.iv + cipher.doFinal(value.toByteArray())
        directory.mkdirs()
        // Written aside and renamed: a process killed halfway leaves the previous value.
        val draft = File(directory, "${file.name}.new")
        draft.writeBytes(sealed)
        if (!draft.renameTo(file)) draft.delete()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun existingKey(): SecretKey? = keyStore().getKey(ALIAS, null) as? SecretKey

    private fun newKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
        init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "ai.trusend.sdk"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
