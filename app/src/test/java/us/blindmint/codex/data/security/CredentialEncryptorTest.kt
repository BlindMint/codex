package us.blindmint.codex.data.security

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class CredentialEncryptorTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        CredentialEncryptor.testPrefsOverride =
            context.getSharedPreferences("test_opds_creds", Context.MODE_PRIVATE).apply {
                edit().clear().commit()
            }
    }

    @After
    fun tearDown() {
        CredentialEncryptor.testPrefsOverride = null
    }

    @Test
    fun consecutiveEncryptCalls_neverCollideAndPreserveBothCredentials() {
        val userKey = CredentialEncryptor.encryptCredential(context, "alice")!!
        val passKey = CredentialEncryptor.encryptCredential(context, "s3cr3t!")!!

        assertNotEquals(userKey, passKey)
        assertEquals("alice", CredentialEncryptor.decryptCredential(context, userKey))
        assertEquals("s3cr3t!", CredentialEncryptor.decryptCredential(context, passKey))
    }

    @Test
    fun blankCredentialsReturnNull_andDeleteRemovesStoredSecret() {
        assertNull(CredentialEncryptor.encryptCredential(context, null))
        assertNull(CredentialEncryptor.encryptCredential(context, ""))
        assertNull(CredentialEncryptor.encryptCredential(context, "   "))

        val key = CredentialEncryptor.encryptCredential(context, "secret-token")!!
        assertEquals("secret-token", CredentialEncryptor.decryptCredential(context, key))

        CredentialEncryptor.deleteCredential(context, key)
        assertNull(CredentialEncryptor.decryptCredential(context, key))
    }
}
