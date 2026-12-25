package dev.ldah.harness.pairing

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.flyfishxu.kadb.cert.KadbPrivateKeyStore
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * App-private ADB private key store, sealed at rest per D23 (D46).
 *
 * The ADB private key is generated once by Kadb, then stored AES-GCM encrypted in
 * device-protected app storage. The wrapping key lives in Android Keystore and never
 * leaves it. Format: version byte (1) || 12-byte IV || ciphertext.
 */
class SealedKeyStore(context: Context) : KadbPrivateKeyStore {
    private val appContext = context.applicationContext

    private val file: File
        get() {
            val protectedContext = appContext.createDeviceProtectedStorageContext()
            return File(File(protectedContext.noBackupFilesDir, DIR), FILE)
        }

    override fun readPrivateKeyPem(): ByteArray? {
        val f = file
        if (!f.isFile) return null
        val blob = f.readBytes()
        require(blob.size > HEADER_SIZE && blob[0] == FORMAT_VERSION.toByte()) {
            "sealed ADB key blob is malformed"
        }
        val iv = blob.copyOfRange(1, 1 + IV_SIZE)
        val ciphertext = blob.copyOfRange(1 + IV_SIZE, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    override fun writePrivateKeyPemAtomic(pem: ByteArray) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(pem)

        val f = file
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, "${f.name}.tmp")
        tmp.outputStream().use { out ->
            out.write(FORMAT_VERSION.toInt())
            out.write(iv)
            out.write(ciphertext)
            out.fd.sync()
        }
        if (!tmp.renameTo(f)) {
            f.delete()
            if (!tmp.renameTo(f)) {
                tmp.delete()
                error("cannot store the sealed ADB key")
            }
        }
    }

    override fun clear() {
        val f = file
        f.delete()
        File(f.parentFile, "${f.name}.tmp").delete()
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val existing = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "ldah.adb.key.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val TAG_BITS = 128
        const val FORMAT_VERSION: Byte = 1
        const val HEADER_SIZE = IV_SIZE + 1
        const val DIR = "pairing"
        const val FILE = "adb_key.sealed"
    }
}
