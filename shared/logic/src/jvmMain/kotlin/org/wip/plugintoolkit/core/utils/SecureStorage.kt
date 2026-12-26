package org.wip.plugintoolkit.core.utils

import co.touchlab.kermit.Logger
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.security.SecureRandom
import java.util.Base64
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal interface MasterKeyStore {
    fun loadOrCreateKey(): ByteArray
}

actual object SecureStorage {
    private const val PREFIX_AES_GCM = "aes-gcm"
    private const val PREFIX_LEGACY_DPAPI = "dpapi"
    private const val PREFIX_LEGACY_AES_ECB = "aes"

    private const val GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val FORMAT_VERSION_BYTE: Byte = 0x01
    private const val MASTER_KEY_BYTES = 32
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
    private const val MIN_GCM_PAYLOAD_BYTES = 1 + GCM_IV_BYTES + GCM_TAG_BYTES
    private const val AAD_DOMAIN_PREFIX = "plugintoolkit-gcm-v1:"

    private val secureRandom = SecureRandom()
    private val keyLock = Any()

    @Volatile
    private var cachedMasterKey: ByteArray? = null

    @Volatile
    private var testKeyStoreOverride: MasterKeyStore? = null

    internal fun setMasterKeyStoreForTesting(store: MasterKeyStore?) {
        synchronized(keyLock) {
            testKeyStoreOverride = store
            cachedMasterKey = null
        }
    }

    actual fun encrypt(clearText: String, aad: String): String {
        if (clearText.isEmpty()) return clearText
        return try {
            val masterKey = getOrLoadMasterKey()
            val iv = ByteArray(GCM_IV_BYTES)
            secureRandom.nextBytes(iv)

            val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(masterKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(buildAadBytes(aad))

            val cipherTextWithTag = cipher.doFinal(clearText.toByteArray(StandardCharsets.UTF_8))
            val envelope = ByteArray(1 + iv.size + cipherTextWithTag.size)
            envelope[0] = FORMAT_VERSION_BYTE
            System.arraycopy(iv, 0, envelope, 1, iv.size)
            System.arraycopy(cipherTextWithTag, 0, envelope, 1 + iv.size, cipherTextWithTag.size)

            "$PREFIX_AES_GCM:${Base64.getEncoder().encodeToString(envelope)}"
        } catch (e: SecureStorageException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "Failed to encrypt secret with AES-256-GCM" }
            throw SecureStorageException("Failed to encrypt secret: ${e.message}", e)
        }
    }

    actual fun decrypt(encryptedText: String, aad: String): String {
        if (encryptedText.isEmpty() || !encryptedText.contains(":")) return encryptedText
        val parts = encryptedText.split(":", limit = 2)
        val prefix = parts[0]
        val payload = parts[1]

        return when (prefix) {
            PREFIX_AES_GCM -> decryptAesGcm(payload, aad)
            PREFIX_LEGACY_DPAPI -> decryptLegacyDpapi(payload)
            PREFIX_LEGACY_AES_ECB -> {
                val msg = "Legacy insecure AES/ECB secret format is no longer supported; re-enter this secret to re-encrypt with AES-GCM."
                Logger.e { msg }
                throw SecureStorageException(msg)
            }
            else -> encryptedText // Unencrypted or unrecognized prefix passthrough
        }
    }

    actual fun needsMigration(encryptedText: String): Boolean {
        return encryptedText.startsWith("$PREFIX_LEGACY_DPAPI:")
    }

    private fun decryptAesGcm(payloadBase64: String, aad: String): String {
        return try {
            val envelope = Base64.getDecoder().decode(payloadBase64)
            if (envelope.size < MIN_GCM_PAYLOAD_BYTES) {
                throw SecureStorageException("Encrypted secret payload is truncated or invalid")
            }
            if (envelope[0] != FORMAT_VERSION_BYTE) {
                throw SecureStorageException("Unsupported encrypted secret version: ${envelope[0]}")
            }

            val iv = envelope.copyOfRange(1, 1 + GCM_IV_BYTES)
            val cipherTextWithTag = envelope.copyOfRange(1 + GCM_IV_BYTES, envelope.size)
            val masterKey = getOrLoadMasterKey()

            val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(masterKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(buildAadBytes(aad))

            val clearBytes = cipher.doFinal(cipherTextWithTag)
            String(clearBytes, StandardCharsets.UTF_8)
        } catch (e: SecureStorageException) {
            Logger.e(e) { "Failed to decrypt AES-GCM secret" }
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "Failed to decrypt or authenticate AES-GCM secret" }
            throw SecureStorageException("Failed to decrypt secret: ${e.message}", e)
        }
    }

    private fun decryptLegacyDpapi(payloadBase64: String): String {
        if (!FileUtils.isWindows) {
            val msg = "Cannot decrypt legacy DPAPI secret on non-Windows platform"
            Logger.e { msg }
            throw SecureStorageException(msg)
        }
        return try {
            val encryptedBytes = Base64.getDecoder().decode(payloadBase64)
            val clearBytes = Crypt32Util.cryptUnprotectData(encryptedBytes)
            String(clearBytes, StandardCharsets.UTF_8)
        } catch (e: Exception) {
            Logger.e(e) { "Failed to decrypt legacy DPAPI secret" }
            throw SecureStorageException("Failed to decrypt legacy DPAPI secret: ${e.message}", e)
        }
    }

    private fun buildAadBytes(aad: String): ByteArray {
        return (AAD_DOMAIN_PREFIX + aad).toByteArray(StandardCharsets.UTF_8)
    }

    private fun getOrLoadMasterKey(): ByteArray {
        cachedMasterKey?.let { return it }
        synchronized(keyLock) {
            cachedMasterKey?.let { return it }
            val store = testKeyStoreOverride ?: defaultPlatformKeyStore()
            val key = store.loadOrCreateKey()
            if (key.size != MASTER_KEY_BYTES) {
                throw SecureStorageException(
                    "Invalid master key length: expected $MASTER_KEY_BYTES bytes, got ${key.size}"
                )
            }
            cachedMasterKey = key
            return key
        }
    }

    private fun defaultPlatformKeyStore(): MasterKeyStore {
        return when {
            FileUtils.isWindows -> WindowsDpapiMasterKeyStore()
            FileUtils.isMac -> MacKeychainMasterKeyStore()
            FileUtils.isLinux -> LinuxSecretServiceMasterKeyStore()
            else -> throw SecureStorageException("No supported OS credential store is available on this platform")
        }
    }

    private fun generateRandomMasterKey(): ByteArray {
        return ByteArray(MASTER_KEY_BYTES).also { secureRandom.nextBytes(it) }
    }

    internal class WindowsDpapiMasterKeyStore(
        private val keyFilePath: String = defaultWindowsKeyFilePath()
    ) : MasterKeyStore {
        override fun loadOrCreateKey(): ByteArray {
            val keyFile = File(keyFilePath)
            if (keyFile.exists()) {
                return try {
                    val protectedBytes = Files.readAllBytes(keyFile.toPath())
                    val unwrapped = Crypt32Util.cryptUnprotectData(protectedBytes)
                    if (unwrapped.size != MASTER_KEY_BYTES) {
                        throw SecureStorageException(
                            "Corrupted DPAPI master key file at $keyFilePath: unexpected key length ${unwrapped.size}"
                        )
                    }
                    unwrapped
                } catch (e: SecureStorageException) {
                    throw e
                } catch (e: Exception) {
                    Logger.e(e) { "Failed to unwrap Windows DPAPI master key from $keyFilePath" }
                    throw SecureStorageException(
                        "Failed to unlock Windows DPAPI master key at $keyFilePath: ${e.message}",
                        e
                    )
                }
            }

            return try {
                val rawKey = generateRandomMasterKey()
                val protectedBytes = Crypt32Util.cryptProtectData(rawKey)
                writeOwnerOnlyBytesAtomically(keyFilePath, protectedBytes)
                Logger.i { "Created new DPAPI-protected 256-bit master key at $keyFilePath" }
                rawKey
            } catch (e: Exception) {
                Logger.e(e) { "Failed to create Windows DPAPI master key at $keyFilePath" }
                throw SecureStorageException(
                    "Failed to create Windows DPAPI master key at $keyFilePath: ${e.message}",
                    e
                )
            }
        }

        companion object {
            private const val WINDOWS_APP_DIR_NAME = "PluginToolkit"
            private const val MASTER_KEY_FILE_NAME = ".master_key.dpapi"

            private fun defaultWindowsKeyFilePath(): String {
                val localAppData = System.getenv("LOCALAPPDATA")?.trim()?.takeIf { it.isNotEmpty() }
                val baseDir = if (localAppData != null) {
                    File(localAppData, WINDOWS_APP_DIR_NAME)
                } else {
                    val userHome = System.getProperty("user.home")?.trim()?.takeIf { it.isNotEmpty() } ?: "."
                    File(userHome, ".plugintoolkit")
                }
                return File(baseDir, MASTER_KEY_FILE_NAME).absolutePath
            }
        }
    }

    private interface MacSecurityFramework : Library {
        fun SecKeychainFindGenericPassword(
            keychainOrArray: Pointer?,
            serviceNameLength: Int,
            serviceName: ByteArray,
            accountNameLength: Int,
            accountName: ByteArray,
            passwordLength: IntByReference,
            passwordData: PointerByReference,
            itemRef: PointerByReference?
        ): Int

        fun SecKeychainAddGenericPassword(
            keychain: Pointer?,
            serviceNameLength: Int,
            serviceName: ByteArray,
            accountNameLength: Int,
            accountName: ByteArray,
            passwordLength: Int,
            passwordData: ByteArray,
            itemRef: PointerByReference?
        ): Int

        fun SecKeychainItemFreeContent(attrList: Pointer?, data: Pointer?): Int
    }

    internal class MacKeychainMasterKeyStore : MasterKeyStore {
        override fun loadOrCreateKey(): ByteArray {
            val security = try {
                Native.load("Security", MacSecurityFramework::class.java)
            } catch (e: Throwable) {
                throw SecureStorageException("macOS Security.framework is unavailable: ${e.message}", e)
            }

            val serviceBytes = KEYCHAIN_SERVICE.toByteArray(StandardCharsets.UTF_8)
            val accountBytes = KEYCHAIN_ACCOUNT.toByteArray(StandardCharsets.UTF_8)
            val lengthRef = IntByReference()
            val dataRef = PointerByReference()

            val findStatus = security.SecKeychainFindGenericPassword(
                null,
                serviceBytes.size,
                serviceBytes,
                accountBytes.size,
                accountBytes,
                lengthRef,
                dataRef,
                null
            )

            if (findStatus == ERR_SEC_SUCCESS) {
                val ptr = dataRef.value
                return try {
                    val encoded = ptr.getByteArray(0, lengthRef.value)
                    decodeBase64MasterKey(String(encoded, StandardCharsets.UTF_8), "macOS Keychain")
                } finally {
                    security.SecKeychainItemFreeContent(null, ptr)
                }
            }

            if (findStatus != ERR_SEC_ITEM_NOT_FOUND) {
                throw SecureStorageException(
                    "macOS Keychain lookup failed with OSStatus $findStatus"
                )
            }

            val rawKey = generateRandomMasterKey()
            val encodedBytes = Base64.getEncoder().encodeToString(rawKey).toByteArray(StandardCharsets.UTF_8)
            val addStatus = security.SecKeychainAddGenericPassword(
                null,
                serviceBytes.size,
                serviceBytes,
                accountBytes.size,
                accountBytes,
                encodedBytes.size,
                encodedBytes,
                null
            )
            if (addStatus != ERR_SEC_SUCCESS) {
                throw SecureStorageException(
                    "macOS Keychain failed to store master key with OSStatus $addStatus"
                )
            }
            Logger.i { "Created new 256-bit master key in macOS Keychain" }
            return rawKey
        }

        companion object {
            private const val KEYCHAIN_SERVICE = "org.wip.plugintoolkit"
            private const val KEYCHAIN_ACCOUNT = "master-key-v1"
            private const val ERR_SEC_SUCCESS = 0
            private const val ERR_SEC_ITEM_NOT_FOUND = -25300
        }
    }

    internal class LinuxSecretServiceMasterKeyStore : MasterKeyStore {
        override fun loadOrCreateKey(): ByteArray {
            val secretToolPath = SECRET_TOOL_CANDIDATES.firstOrNull { File(it).canExecute() }
                ?: throw SecureStorageException(
                    "Linux Secret Service CLI 'secret-tool' is not installed at a standard path " +
                        "(${SECRET_TOOL_CANDIDATES.joinToString()}). Install libsecret-tools and ensure " +
                        "a Secret Service daemon is running."
                )

            val existing = runProcessWithTimeout(
                command = listOf(
                    secretToolPath, "lookup",
                    "service", SECRET_SERVICE_NAME,
                    "account", SECRET_ACCOUNT_NAME
                ),
                stdinBytes = null
            )
            if (existing.exitCode == 0) {
                val trimmed = existing.stdout.trim()
                if (trimmed.isNotEmpty()) {
                    return decodeBase64MasterKey(trimmed, "Linux Secret Service")
                }
            }

            val rawKey = generateRandomMasterKey()
            val encoded = Base64.getEncoder().encodeToString(rawKey)
            val storeResult = runProcessWithTimeout(
                command = listOf(
                    secretToolPath, "store",
                    "--label=$SECRET_LABEL",
                    "service", SECRET_SERVICE_NAME,
                    "account", SECRET_ACCOUNT_NAME
                ),
                stdinBytes = encoded.toByteArray(StandardCharsets.UTF_8)
            )
            if (storeResult.exitCode != 0) {
                throw SecureStorageException(
                    "Linux Secret Service failed to store master key (exit=${storeResult.exitCode}): ${storeResult.stderr.trim()}"
                )
            }
            Logger.i { "Created new 256-bit master key in Linux Secret Service" }
            return rawKey
        }

        private data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String)

        private fun runProcessWithTimeout(command: List<String>, stdinBytes: ByteArray?): ProcessResult {
            val process = try {
                ProcessBuilder(command).start()
            } catch (e: Exception) {
                throw SecureStorageException("Failed to execute '${command.first()}': ${e.message}", e)
            }

            val stdoutBuffer = ByteArrayOutputStream()
            val stderrBuffer = ByteArrayOutputStream()
            val stdoutThread = Thread {
                runCatching { process.inputStream.copyTo(stdoutBuffer) }
            }.apply { isDaemon = true; start() }
            val stderrThread = Thread {
                runCatching { process.errorStream.copyTo(stderrBuffer) }
            }.apply { isDaemon = true; start() }

            try {
                if (stdinBytes != null) {
                    process.outputStream.use { it.write(stdinBytes); it.flush() }
                } else {
                    process.outputStream.close()
                }
            } catch (_: Exception) {
                // Process may exit early; waitFor/stderr will report the reason.
            }

            val finished = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                throw SecureStorageException("Timed out waiting for '${command.first()}' after ${COMMAND_TIMEOUT_SECONDS}s")
            }
            stdoutThread.join(STREAM_JOIN_TIMEOUT_MS)
            stderrThread.join(STREAM_JOIN_TIMEOUT_MS)

            return ProcessResult(
                exitCode = process.exitValue(),
                stdout = stdoutBuffer.toString(StandardCharsets.UTF_8),
                stderr = stderrBuffer.toString(StandardCharsets.UTF_8)
            )
        }

        companion object {
            private val SECRET_TOOL_CANDIDATES = listOf(
                "/usr/bin/secret-tool",
                "/bin/secret-tool",
                "/usr/local/bin/secret-tool"
            )
            private const val SECRET_SERVICE_NAME = "org.wip.plugintoolkit"
            private const val SECRET_ACCOUNT_NAME = "master-key-v1"
            private const val SECRET_LABEL = "PluginToolkit Master Key"
            private const val COMMAND_TIMEOUT_SECONDS = 10L
            private const val STREAM_JOIN_TIMEOUT_MS = 2000L
        }
    }

    private fun decodeBase64MasterKey(base64Key: String, storeName: String): ByteArray {
        val decoded = try {
            Base64.getDecoder().decode(base64Key.trim())
        } catch (e: Exception) {
            throw SecureStorageException("Corrupted master key in $storeName: invalid Base64", e)
        }
        if (decoded.size != MASTER_KEY_BYTES) {
            throw SecureStorageException(
                "Corrupted master key in $storeName: expected $MASTER_KEY_BYTES bytes, got ${decoded.size}"
            )
        }
        return decoded
    }
}

private const val WINDOWS_ACL_ATTRIBUTE_NAME = "acl:acl"
private val OWNER_ONLY_POSIX_PERMS: Set<PosixFilePermission> =
    PosixFilePermissions.fromString("rw-------")
private val OWNER_ONLY_ACL_PERMS: Set<AclEntryPermission> = EnumSet.of(
    AclEntryPermission.READ_DATA,
    AclEntryPermission.WRITE_DATA,
    AclEntryPermission.APPEND_DATA,
    AclEntryPermission.READ_NAMED_ATTRS,
    AclEntryPermission.WRITE_NAMED_ATTRS,
    AclEntryPermission.READ_ATTRIBUTES,
    AclEntryPermission.WRITE_ATTRIBUTES,
    AclEntryPermission.DELETE,
    AclEntryPermission.READ_ACL,
    AclEntryPermission.WRITE_ACL,
    AclEntryPermission.WRITE_OWNER,
    AclEntryPermission.SYNCHRONIZE
)

internal actual fun writeOwnerOnlyFileAtomically(path: String, content: String) {
    writeOwnerOnlyBytesAtomically(path, content.toByteArray(StandardCharsets.UTF_8))
}

internal actual fun writeOwnerOnlyBytesAtomically(path: String, bytes: ByteArray) {
    val targetPath = File(path).absoluteFile.toPath()
    val parentPath = targetPath.parent ?: File(".").absoluteFile.toPath()
    val tempPath = parentPath.resolve("${targetPath.fileName}.${UUID.randomUUID()}.tmp")

    try {
        Files.createDirectories(parentPath)
        val fileStore = Files.getFileStore(parentPath)
        when {
            fileStore.supportsFileAttributeView(PosixFileAttributeView::class.java) -> {
                val posixAttr = PosixFilePermissions.asFileAttribute(OWNER_ONLY_POSIX_PERMS)
                Files.newByteChannel(
                    tempPath,
                    EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                    posixAttr
                ).use { channel ->
                    writeAllBytesToChannel(channel, bytes)
                }
            }
            fileStore.supportsFileAttributeView(AclFileAttributeView::class.java) -> {
                openRestrictedAclTempChannel(tempPath, parentPath).use { channel ->
                    val aclView = Files.getFileAttributeView(tempPath, AclFileAttributeView::class.java)
                    if (aclView != null) {
                        val ownerPrincipal = aclView.owner
                        aclView.acl = listOf(buildOwnerOnlyAclEntry(ownerPrincipal))
                    }
                    writeAllBytesToChannel(channel, bytes)
                }
            }
            else -> {
                Files.newByteChannel(
                    tempPath,
                    EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                ).use { channel ->
                    writeAllBytesToChannel(channel, bytes)
                }
            }
        }
        moveOwnerOnlyTempAtomically(tempPath, targetPath)
    } catch (t: Throwable) {
        runCatching { Files.deleteIfExists(tempPath) }
        throw t
    }
}

private fun openRestrictedAclTempChannel(tempPath: Path, parentPath: Path): SeekableByteChannel {
    val createOptions = EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    val preResolvedOwner = resolveCurrentUserPrincipal(parentPath)
    if (preResolvedOwner != null) {
        try {
            val aclAttr = aclFileAttribute(listOf(buildOwnerOnlyAclEntry(preResolvedOwner)))
            return Files.newByteChannel(tempPath, createOptions, aclAttr)
        } catch (t: Throwable) {
            Logger.v { "SecureStorage: Could not supply initial ACL attribute on create; enforcing via AclFileAttributeView: ${t.message}" }
        }
    }
    return Files.newByteChannel(tempPath, createOptions)
}

private fun resolveCurrentUserPrincipal(referencePath: Path): UserPrincipal? {
    val lookupService = referencePath.fileSystem.userPrincipalLookupService
    val userName = System.getProperty("user.name")?.trim().orEmpty()
    val userDomain = System.getenv("USERDOMAIN")?.trim().orEmpty()
    val candidates = buildList {
        if (userDomain.isNotEmpty() && userName.isNotEmpty()) {
            add("$userDomain\\$userName")
        }
        if (userName.isNotEmpty()) {
            add(userName)
        }
    }
    for (candidate in candidates) {
        try {
            return lookupService.lookupPrincipalByName(candidate)
        } catch (_: Throwable) {
            // Try next candidate
        }
    }
    return null
}

private fun buildOwnerOnlyAclEntry(owner: UserPrincipal): AclEntry {
    return AclEntry.newBuilder()
        .setType(AclEntryType.ALLOW)
        .setPrincipal(owner)
        .setPermissions(OWNER_ONLY_ACL_PERMS)
        .build()
}

private fun aclFileAttribute(entries: List<AclEntry>): FileAttribute<List<AclEntry>> {
    return object : FileAttribute<List<AclEntry>> {
        override fun name(): String = WINDOWS_ACL_ATTRIBUTE_NAME
        override fun value(): List<AclEntry> = entries
    }
}

private fun writeAllBytesToChannel(channel: SeekableByteChannel, bytes: ByteArray) {
    val buffer = ByteBuffer.wrap(bytes)
    while (buffer.hasRemaining()) {
        channel.write(buffer)
    }
}

private fun moveOwnerOnlyTempAtomically(source: Path, target: Path) {
    try {
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
    }
}
