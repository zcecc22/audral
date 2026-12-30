package xyz.frentzel.audral.core.crypto

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeystorePasswordVaultTest {
    @Test
    fun sealsAndOpens() {
        val sealed = KeystorePasswordVault().seal("pä:ss wörd")
        assertEquals("pä:ss wörd", KeystorePasswordVault().open(sealed))
        assertFalse(sealed.bytes.contentEquals(KeystorePasswordVault().seal("pä:ss wörd").bytes))
        sealed.bytes[sealed.bytes.lastIndex] = (sealed.bytes.last() + 1).toByte()
        assertNull(KeystorePasswordVault().open(sealed))
    }
}
