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
import java.io.File

class DevCommand : NoOpCliktCommand(name = "dev") {
    override fun help(context: Context): String = "Plugin author and signing utilities."

    init {
        subcommands(DevKeygenCommand(), DevVerifyCommand())
    }
}

private class DevKeygenCommand : ToolkitSubcommand("keygen", "Generate an RSA-2048 signing key pair.") {
    private val outDir by option("--out-dir", help = "Optional directory to write private.key and public.key")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.MINIMAL) { session ->
            val keyPair = session.client.generateKeyPair()
            if (!outDir.isNullOrBlank()) {
                val dir = File(outDir!!).apply { mkdirs() }
                File(dir, "private.key").writeText(keyPair.privateKeyBase64, Charsets.UTF_8)
                File(dir, "public.key").writeText(keyPair.publicKeyBase64, Charsets.UTF_8)
                if (cliCtx.config.outputMode == OutputMode.JSON) {
                    cliCtx.renderer.emitJson(
                        mapOf(
                            "privateKeyPath" to File(dir, "private.key").path,
                            "publicKeyPath" to File(dir, "public.key").path
                        )
                    )
                } else {
                    cliCtx.renderer.emitInfo("Generated RSA-2048 key pair in '${dir.path}'.")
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
        val resolvedKey = File(publicKey).takeIf { it.exists() && it.isFile }?.readText(Charsets.UTF_8)?.trim() ?: publicKey.trim()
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
