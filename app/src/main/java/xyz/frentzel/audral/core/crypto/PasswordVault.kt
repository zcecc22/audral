package xyz.frentzel.audral.core.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.BLOCK_MODE_GCM
import android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE
import android.security.keystore.KeyProperties.PURPOSE_DECRYPT
import android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.Key
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** A password as the database holds it: the GCM nonce, then the encrypted text and its tag. */
class SealedPassword(val bytes: ByteArray)

/** Encrypts server passwords at rest. An interface because the JVM tests have no Android Keystore. */
interface PasswordVault {
    @Throws(IOException::class)
    fun seal(password: String): SealedPassword

    /** Null when it can't be read any more, for example because the key is gone: ask for it again. */
    fun open(sealed: SealedPassword): String?
}

/**
 * Seals with an AES key that lives in the phone's Keystore and can't leave it.
 *
 * Unlike most secrets this one must be readable while the phone is locked: the next track and the
 * downloads have to go on with the screen off. So the key asks for neither an unlocked phone nor a
 * fingerprint.
 */
class KeystorePasswordVault : PasswordVault {
    private val key: Key by lazy {
        val store = KeyStore.getInstance(PROVIDER)
        store.load(null)
        store.getKey(KEY_NAME, null) ?: with(KeyGenerator.getInstance("AES", PROVIDER)) {
            init(
                KeyGenParameterSpec.Builder(KEY_NAME, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(BLOCK_MODE_GCM)
                    .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }

    override fun seal(password: String): SealedPassword = try {
        with(Cipher.getInstance(CIPHER)) {
            // The Keystore picks a fresh nonce each time, and refuses one from us.
            init(Cipher.ENCRYPT_MODE, key)
            SealedPassword(iv + doFinal(password.toByteArray()))
        }
    } catch (e: GeneralSecurityException) {
        throw IOException("Android couldn't store the password", e)
    } catch (e: ProviderException) {
        throw IOException("Android couldn't store the password", e)
    }

    override fun open(sealed: SealedPassword): String? = try {
        with(Cipher.getInstance(CIPHER)) {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed.bytes, 0, NONCE_BYTES))
            doFinal(sealed.bytes, NONCE_BYTES, sealed.bytes.size - NONCE_BYTES).decodeToString()
        }
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: ProviderException) {
        null // The Keystore itself failed.
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val KEY_NAME = "server_passwords"
        const val CIPHER = "AES/GCM/NoPadding"
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
    }
}
