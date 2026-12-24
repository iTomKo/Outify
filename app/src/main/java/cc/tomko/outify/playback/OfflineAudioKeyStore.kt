package cc.tomko.outify.playback

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Protects librespot's per-file audio keys with an AES key held by Android Keystore.
 * Only the authenticated ciphertext is written beside the encrypted audio file.
 */
@Singleton
class OfflineAudioKeyStore @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val directory = File(context.filesDir, "offline/audio")

    @Synchronized
    fun store(fileId: String, audioKey: ByteArray): Boolean {
        return try {
            validateFileId(fileId)
            require(audioKey.size == AUDIO_KEY_SIZE) { "Unexpected audio key size" }
            writeEncrypted(fileId, audioKey)
            true
        } catch (error: Exception) {
            Log.e(TAG, "Could not protect offline audio key for $fileId", error)
            false
        } finally {
            audioKey.fill(0)
        }
    }

    @Synchronized
    fun containsProtectedKey(fileId: String): Boolean {
        return try {
            validateFileId(fileId)
            val stored = File(directory, "$fileId$KEY_SUFFIX").readBytes()
            try {
                val audioKey = decrypt(stored)
                audioKey.fill(0)
                true
            } finally {
                stored.fill(0)
            }
        } catch (_: Exception) {
            false
        }
    }

    /** Loads protected keys into librespot's in-memory key map after native initialization. */
    @Synchronized
    fun loadIntoNative() {
        if (!directory.isDirectory) return
        directory.listFiles { file -> file.isFile && file.name.endsWith(KEY_SUFFIX) }
            ?.forEach { file ->
                val fileId = file.name.removeSuffix(KEY_SUFFIX)
                try {
                    validateFileId(fileId)
                    val stored = file.readBytes()
                    val audioKey = try {
                        if (stored.size == AUDIO_KEY_SIZE) {
                            // Migrate raw keys from development builds to Keystore-wrapped files.
                            stored.copyOf().also { writeEncrypted(fileId, it) }
                        } else {
                            decrypt(stored)
                        }
                    } finally {
                        // Old development builds wrote the raw audio key to this file.
                        stored.fill(0)
                    }
                    try {
                        if (!OfflineNative.nativeRegisterAudioKey(fileId, audioKey)) {
                            Log.w(TAG, "Native librespot rejected offline audio key for $fileId")
                        }
                    } finally {
                        audioKey.fill(0)
                    }
                } catch (error: Exception) {
                    // This includes keys restored without their device-bound Keystore key.
                    Log.w(TAG, "Skipping unreadable offline audio key for $fileId", error)
                } catch (error: LinkageError) {
                    // A stale native library may not yet export the key-registration JNI method.
                    Log.w(TAG, "Native librespot cannot register offline audio keys", error)
                    return
                }
            }
    }

    private fun writeEncrypted(fileId: String, audioKey: ByteArray) {
        directory.mkdirs()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(audioKey)
        val blob = byteArrayOf(FORMAT_VERSION) + iv + ciphertext
        val target = File(directory, "$fileId$KEY_SUFFIX")
        val temporary = File(directory, "$fileId$KEY_SUFFIX.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(blob)
                output.fd.sync()
            }
            try {
                Files.move(
                    temporary.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temporary.delete()
        }
    }

    private fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size == ENCRYPTED_BLOB_SIZE && blob[0] == FORMAT_VERSION) {
            "Invalid protected audio key file"
        }
        val iv = blob.copyOfRange(1, 1 + GCM_IV_SIZE)
        val ciphertext = blob.copyOfRange(1 + GCM_IV_SIZE, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), javax.crypto.spec.GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext).also {
            require(it.size == AUDIO_KEY_SIZE) { "Unexpected decrypted audio key size" }
        }
    }

    private fun wrappingKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private fun validateFileId(fileId: String) {
        require(fileId.length == FILE_ID_HEX_LENGTH && fileId.all { it in '0'..'9' || it in 'a'..'f' }) {
            "Invalid offline audio file ID"
        }
    }

    private companion object {
        const val TAG = "OfflineAudioKeys"
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val KEY_ALIAS = "outify_offline_audio_key_wrap_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_SUFFIX = ".key"
        const val FILE_ID_HEX_LENGTH = 40
        const val AUDIO_KEY_SIZE = 16
        const val GCM_IV_SIZE = 12
        const val GCM_TAG_BITS = 128
        const val FORMAT_VERSION: Byte = 1
        const val ENCRYPTED_BLOB_SIZE = 1 + GCM_IV_SIZE + AUDIO_KEY_SIZE + GCM_TAG_BITS / 8
    }
}
