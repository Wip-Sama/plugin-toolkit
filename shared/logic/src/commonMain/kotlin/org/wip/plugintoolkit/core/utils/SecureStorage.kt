package org.wip.plugintoolkit.core.utils

/**
 * Exception thrown when platform secure storage encryption, decryption, or master key
 * retrieval fails. Callers must treat this as fail-closed rather than substituting empty text.
 */
class SecureStorageException(
    message: String,
    cause: Throwable? = null
) : SecurityException(message, cause)

/**
 * Provides access to platform-backed authenticated encryption (`AES/GCM/NoPadding`) keyed by a
 * random 256-bit master key stored in the OS credential store (Windows DPAPI, macOS Keychain,
 * Linux Secret Service).
 */
expect object SecureStorage {
    /**
     * Encrypts [clearText] using `AES/GCM/NoPadding` with a fresh random 96-bit IV and optional
     * additional authenticated data ([aad]).
     */
    fun encrypt(clearText: String, aad: String = ""): String

    /**
     * Decrypts [encryptedText] back to clear-text using optional [aad].
     *
     * Throws [SecureStorageException] if decryption fails, authentication fails, or a legacy
     * insecure ciphertext format is encountered.
     */
    fun decrypt(encryptedText: String, aad: String = ""): String

    /**
     * Returns `true` if [encryptedText] uses a supported legacy format (such as `dpapi:`) that
     * can be transparently re-encrypted to `aes-gcm:`.
     */
    fun needsMigration(encryptedText: String): Boolean
}

/**
 * Atomically writes UTF-8 [content] to [path] with owner-only file permissions (`0600` on POSIX,
 * current-user-only DACL on Windows NTFS) applied before any bytes are written.
 */
internal expect fun writeOwnerOnlyFileAtomically(path: String, content: String)

/**
 * Atomically writes [bytes] to [path] with owner-only file permissions (`0600` on POSIX,
 * current-user-only DACL on Windows NTFS) applied before any bytes are written.
 */
internal expect fun writeOwnerOnlyBytesAtomically(path: String, bytes: ByteArray)
