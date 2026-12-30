package org.wip.plugintoolkit.core.utils

import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SecureStorageTest {

    @AfterTest
    fun tearDown() {
        SecureStorage.setMasterKeyStoreForTesting(null)
    }

    private fun fixedTestKeyStore(bytes: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }): MasterKeyStore {
        return object : MasterKeyStore {
            override fun loadOrCreateKey(): ByteArray = bytes.copyOf()
        }
    }

    @Test
    fun testEncryptDecryptUsesAesGcmWithRandomIv() {
        SecureStorage.setMasterKeyStoreForTesting(fixedTestKeyStore())
        val clearText = "superSecretPassword123!"

        val encrypted1 = SecureStorage.encrypt(clearText, aad = "setting:test")
        val encrypted2 = SecureStorage.encrypt(clearText, aad = "setting:test")

        assertNotEquals(clearText, encrypted1)
        assertTrue(encrypted1.startsWith("aes-gcm:"), "Expected aes-gcm prefix, got: $encrypted1")
        assertTrue(encrypted2.startsWith("aes-gcm:"), "Expected aes-gcm prefix, got: $encrypted2")
        assertNotEquals(encrypted1, encrypted2, "Each encryption must use a fresh random 96-bit IV")

        assertEquals(clearText, SecureStorage.decrypt(encrypted1, aad = "setting:test"))
        assertEquals(clearText, SecureStorage.decrypt(encrypted2, aad = "setting:test"))
    }

    @Test
    fun testAadMismatchAndTamperingFailClosed() {
        SecureStorage.setMasterKeyStoreForTesting(fixedTestKeyStore())
        val encrypted = SecureStorage.encrypt("top-secret", aad = "plugin-setting:a:token")

        assertFailsWith<SecureStorageException> {
            SecureStorage.decrypt(encrypted, aad = "plugin-setting:b:token")
        }

        val payload = encrypted.removePrefix("aes-gcm:")
        val raw = Base64.getDecoder().decode(payload)
        raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0xFF).toByte()
        val tampered = "aes-gcm:" + Base64.getEncoder().encodeToString(raw)

        assertFailsWith<SecureStorageException> {
            SecureStorage.decrypt(tampered, aad = "plugin-setting:a:token")
        }
    }

    @Test
    fun testLegacyAesEcbIsRejected() {
        SecureStorage.setMasterKeyStoreForTesting(fixedTestKeyStore())
        val error = assertFailsWith<SecureStorageException> {
            SecureStorage.decrypt("aes:AAAA")
        }
        assertTrue(error.message?.contains("AES/ECB", ignoreCase = true) == true)
    }

    @Test
    fun testMasterKeyStoreFailureFailsClosed() {
        SecureStorage.setMasterKeyStoreForTesting(object : MasterKeyStore {
            override fun loadOrCreateKey(): ByteArray {
                throw SecureStorageException("OS keyring unavailable")
            }
        })
        assertFailsWith<SecureStorageException> {
            SecureStorage.encrypt("secret")
        }
    }

    @Test
    fun testEmptyString() {
        val clearText = ""
        val encrypted = SecureStorage.encrypt(clearText)
        assertEquals("", encrypted)

        val decrypted = SecureStorage.decrypt(clearText)
        assertEquals("", decrypted)
    }

    @Test
    fun testUnencryptedFallback() {
        val text = "not_encrypted"
        val decrypted = SecureStorage.decrypt(text)
        assertEquals(text, decrypted)
    }

    @Test
    fun testWindowsDpapiMasterKeyPersistenceAndLegacyMigration() {
        if (!FileUtils.isWindows) return
        val tempDir = Files.createTempDirectory("ptk-dpapi-key-test-").toFile()
        try {
            val keyFile = File(tempDir, ".master_key.dpapi")
            val store1 = SecureStorage.WindowsDpapiMasterKeyStore(keyFile.absolutePath)
            val key1 = store1.loadOrCreateKey()
            assertEquals(32, key1.size)
            assertTrue(keyFile.exists())

            // Re-loading must return the exact same unwrapped 256-bit key
            val store2 = SecureStorage.WindowsDpapiMasterKeyStore(keyFile.absolutePath)
            val key2 = store2.loadOrCreateKey()
            assertTrue(key1.contentEquals(key2))

            // Verify owner-only ACL on key file
            val aclView = Files.getFileAttributeView(keyFile.toPath(), AclFileAttributeView::class.java)
            if (aclView != null) {
                assertEquals(1, aclView.acl.size, "Expected single owner-only ACL entry")
                assertEquals(aclView.owner, aclView.acl.first().principal())
            }
            val posixView = Files.getFileAttributeView(keyFile.toPath(), PosixFileAttributeView::class.java)
            if (posixView != null) {
                val perms = posixView.readAttributes().permissions()
                assertFalse(perms.contains(PosixFilePermission.GROUP_READ))
                assertFalse(perms.contains(PosixFilePermission.OTHERS_READ))
            }

            // Legacy dpapi: payload decrypts and reports needsMigration = true
            val legacyBytes = Crypt32Util.cryptProtectData("legacy-val".toByteArray(StandardCharsets.UTF_8))
            val legacyEncoded = "dpapi:" + Base64.getEncoder().encodeToString(legacyBytes)
            assertTrue(SecureStorage.needsMigration(legacyEncoded))
            assertEquals("legacy-val", SecureStorage.decrypt(legacyEncoded))
            assertFalse(SecureStorage.needsMigration("aes-gcm:AAAA"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
