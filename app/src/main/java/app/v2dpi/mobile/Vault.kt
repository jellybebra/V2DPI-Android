package app.v2dpi.mobile

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One authenticated local snapshot. Credentials never enter intents or saved state. */
object Vault {
    private const val ALIAS = "mobile.profile.v1"
    private const val STORE = "AndroidKeyStore"
    private const val CIPHER = "AES/GCM/NoPadding"
    private const val IV_LENGTH = 12

    private fun file(c: Context) = AtomicFile(File(c.noBackupFilesDir, "profile.bin"))

    private fun key(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance(STORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
        generator.init(KeyGenParameterSpec.Builder(ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        return generator.generateKey()
    }

    @Synchronized fun read(c: Context): Profile {
        val f = file(c)
        if (!f.baseFile.exists()) return Profile()
        val contents = f.readFully()
        require(contents.size > IV_LENGTH + 16)
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, contents, 0, IV_LENGTH))
        return Profile.decode(String(cipher.doFinal(contents, IV_LENGTH, contents.size - IV_LENGTH), Charsets.UTF_8))
    }

    @Synchronized fun write(c: Context, profile: Profile) {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        val encrypted = cipher.doFinal(profile.encode().toByteArray())
        check(cipher.iv.size == IV_LENGTH)
        val f = file(c)
        val output = f.startWrite()
        try {
            output.write(cipher.iv)
            output.write(encrypted)
            f.finishWrite(output)
        } catch (e: Exception) {
            f.failWrite(output)
            throw e
        }
    }

    @Synchronized fun reset(c: Context) {
        file(c).delete()
        KeyStore.getInstance(STORE).apply { load(null) }.deleteEntry(ALIAS)
    }
}
