package org.wip.plugintoolkit.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.OutputMode
import org.wip.plugintoolkit.cli.core.ToolkitSubcommand
import org.wip.plugintoolkit.control.StandaloneInitProfile
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.EnumSet

/**
 * Writes sensitive key material to [target] with strict owner-only filesystem permissions:
 * - POSIX (`0600` / `rw-------`) created atomically via temp-file attribute + move.
 * - Windows NTFS DACL restricted solely to the current file owner before writing secret bytes.
 */
internal fun writeOwnerOnlyTextFile(target: Path, content: String) {
    val parent = target.toAbsolutePath().parent
    if (parent != null) {
        Files.createDirectories(parent)
    }
    val dir = parent ?: Path.of(".")
    val supportedViews = dir.fileSystem.supportedFileAttributeViews()
    val bytes = content.toByteArray(Charsets.UTF_8)

    if ("posix" in supportedViews) {
        val ownerOnlyPerms = PosixFilePermissions.fromString("rw-------")
        val attr = PosixFilePermissions.asFileAttribute(ownerOnlyPerms)
        val tmp = Files.createTempFile(dir, ".ptk-key-", ".tmp", attr)
        try {
            Files.write(tmp, bytes)
            moveReplacing(tmp, target)
            Files.setPosixFilePermissions(target, ownerOnlyPerms)
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            throw t
        }
        return
    }

    if ("acl" in supportedViews) {
        val tmp = Files.createTempFile(dir, ".ptk-key-", ".tmp")
        try {
            restrictWindowsAclToCurrentOwner(tmp)
            Files.write(tmp, bytes)
            moveReplacing(tmp, target)
            restrictWindowsAclToCurrentOwner(target)
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            throw t
        }
        return
    }

    val tmp = Files.createTempFile(dir, ".ptk-key-", ".tmp")
    try {
        val tmpFile = tmp.toFile()
        tmpFile.setReadable(false, false)
        tmpFile.setWritable(false, false)
        tmpFile.setExecutable(false, false)
        tmpFile.setReadable(true, true)
        tmpFile.setWritable(true, true)
        Files.write(tmp, bytes)
        moveReplacing(tmp, target)
    } catch (t: Throwable) {
        runCatching { Files.deleteIfExists(tmp) }
        throw t
    }
}

private fun restrictWindowsAclToCurrentOwner(path: Path) {
    val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
        ?: error("ACL view unavailable for '$path'.")
    val owner = Files.getOwner(path)
    val ownerEntry = AclEntry.newBuilder()
        .setType(AclEntryType.ALLOW)
        .setPrincipal(owner)
        .setPermissions(EnumSet.allOf(AclEntryPermission::class.java))
        .build()
    aclView.acl = listOf(ownerEntry)
}

private fun moveReplacing(source: Path, target: Path) {
    try {
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
    }
}

class DevCommand : NoOpCliktCommand(name = "dev") {
    override fun help(context: Context): String = "Plugin author and signing utilities."

    init {
        subcommands(DevKeygenCommand(), DevVerifyCommand())
    }
}

private class DevKeygenCommand : ToolkitSubcommand("keygen", "Generate an RSA-2048 signing key pair.") {
    private val outDir by option("--out-dir", help = "Optional directory to write private.key and public.key")

    override fun run() {
        val targetOutDir = outDir?.let { raw ->
            if (raw.isBlank()) {
                cliCtx.renderer.emitError("Option --out-dir must not be blank.", ToolkitErrorCode.INVALID_PARAMS)
                throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
            }
            val dir = File(raw)
            if (dir.exists() && !dir.isDirectory) {
                cliCtx.renderer.emitError("Option --out-dir '$raw' exists and is not a directory.", ToolkitErrorCode.INVALID_PARAMS)
                throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
            }
            dir
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val keyPair = session.client.generateKeyPair()
            if (targetOutDir != null) {
                targetOutDir.mkdirs()
                val privateKeyFile = File(targetOutDir, "private.key")
                val publicKeyFile = File(targetOutDir, "public.key")
                writeOwnerOnlyTextFile(privateKeyFile.toPath(), keyPair.privateKeyBase64)
                publicKeyFile.writeText(keyPair.publicKeyBase64, Charsets.UTF_8)
                if (cliCtx.renderer.isMachineOutput) {
                    cliCtx.renderer.emitJson(
                        mapOf(
                            "privateKeyPath" to privateKeyFile.path,
                            "publicKeyPath" to publicKeyFile.path
                        )
                    )
                } else {
                    cliCtx.renderer.emitInfo("Generated RSA-2048 key pair in '${targetOutDir.path}'.")
                }
            } else {
                when (cliCtx.config.outputMode) {
                    OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(keyPair)
                    OutputMode.QUIET -> cliCtx.renderer.emitRaw(keyPair.publicKeyBase64)
                    OutputMode.HUMAN -> cliCtx.renderer.emitKeyValues(
                        title = "Generated RSA-2048 Key Pair",
                        entries = listOf(
                            "Public Key" to keyPair.publicKeyBase64,
                            "Private Key" to keyPair.privateKeyBase64
                        )
                    )
                }
            }
        }
    }
}

private class DevVerifyCommand : ToolkitSubcommand("verify", "Verify a plugin JAR signature against a trusted RSA public key.") {
    private val jarPath by argument(name = "jarPath", help = "Path to the signed plugin JAR")
    private val publicKey by option("--public-key", help = "Base64 public key string or path to a public key file").required()

    override fun run() {
        if (publicKey.isBlank()) {
            cliCtx.renderer.emitError("Option --public-key must not be blank.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        val resolvedKey = cliCtx.runHandled {
            File(publicKey).takeIf { it.exists() && it.isFile }?.readText(Charsets.UTF_8)?.trim() ?: publicKey.trim()
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val result = session.client.verifyJar(jarPath, resolvedKey)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(result)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(result.valid.toString())
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo(
                    if (result.valid) "Signature VALID for '${result.jarPath}'."
                    else "Signature INVALID for '${result.jarPath}'."
                )
            }
            if (!result.valid) {
                throw ProgramResult(CliExitCodes.SECURITY_BLOCKED)
            }
        }
    }
}
