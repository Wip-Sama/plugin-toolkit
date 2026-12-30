package org.wip.plugintoolkit.features.plugin.logic

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Job
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.util.Base64
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.CRC32
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PluginSecurityHardeningTest {

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("plugin_security_hardening_test_").toFile()
    }

    @AfterTest
    fun tearDown() {
        deleteFileOrDirectoryQuietly(tempDir.absolutePath)
    }

    private fun jdkTool(name: String): String {
        val javaHome = System.getProperty("java.home")
        val isWin = System.getProperty("os.name", "").lowercase().contains("win")
        val exeName = if (isWin) "$name.exe" else name
        val binFile = File(File(javaHome, "bin"), exeName)
        assertTrue(binFile.exists(), "Expected JDK tool at ${binFile.absolutePath}")
        return binFile.absolutePath
    }

    private fun runTool(vararg args: String) {
        val process = ProcessBuilder(*args)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        assertEquals(0, exitCode, "Tool failed (${args.joinToString(" ")}):\n$output")
    }

    private data class KeyMaterial(
        val keystoreFile: File,
        val alias: String,
        val password: String,
        val pemCertificate: String,
        val rawBase64Certificate: String,
        val pemSpkiPublicKey: String,
        val rawBase64SpkiPublicKey: String
    )

    private fun generateKeystoreAndMaterial(
        name: String,
        keyAlg: String,
        keySize: Int? = null
    ): KeyMaterial {
        val keystore = File(tempDir, "$name.p12")
        val alias = "plugin-$name"
        val password = "changeit123"

        val keytoolArgs = mutableListOf(
            jdkTool("keytool"),
            "-genkeypair",
            "-storetype", "PKCS12",
            "-keystore", keystore.absolutePath,
            "-storepass", password,
            "-keypass", password,
            "-alias", alias,
            "-keyalg", keyAlg,
            "-dname", "CN=PluginTest-$name, O=PluginToolkit, C=US",
            "-validity", "365"
        )
        if (keySize != null) {
            keytoolArgs.addAll(listOf("-keysize", keySize.toString()))
        }
        runTool(*keytoolArgs.toTypedArray())

        val ks = KeyStore.getInstance("PKCS12")
        FileInputStream(keystore).use { ks.load(it, password.toCharArray()) }
        val cert = ks.getCertificate(alias)
        val rawBase64Cert = Base64.getEncoder().encodeToString(cert.encoded)
        val pemCert = buildString {
            appendLine("-----BEGIN CERTIFICATE-----")
            rawBase64Cert.chunked(64).forEach { appendLine(it) }
            appendLine("-----END CERTIFICATE-----")
        }
        val rawBase64Spki = Base64.getEncoder().encodeToString(cert.publicKey.encoded)
        val pemSpki = buildString {
            appendLine("-----BEGIN PUBLIC KEY-----")
            rawBase64Spki.chunked(64).forEach { appendLine(it) }
            appendLine("-----END PUBLIC KEY-----")
        }
        return KeyMaterial(
            keystoreFile = keystore,
            alias = alias,
            password = password,
            pemCertificate = pemCert,
            rawBase64Certificate = rawBase64Cert,
            pemSpkiPublicKey = pemSpki,
            rawBase64SpkiPublicKey = rawBase64Spki
        )
    }

    private fun createSampleUnsignedJar(name: String): File {
        val jarFile = File(tempDir, name)
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name("Created-By")] = "PluginSecurityHardeningTest"
        }
        JarOutputStream(FileOutputStream(jarFile), manifest).use { jos ->
            jos.putNextEntry(JarEntry("META-INF/manifest.json"))
            jos.write("""{"manifestVersion":"1.0","plugin":{"id":"org.test.signed","name":"Signed","version":"1.0.0","description":""},"requirements":{"minMemoryMb":0,"minExecutionTimeMs":0}}""".toByteArray())
            jos.closeEntry()

            jos.putNextEntry(JarEntry("org/test/Payload.txt"))
            jos.write("trusted payload".toByteArray())
            jos.closeEntry()
        }
        return jarFile
    }

    private fun signJar(jarFile: File, material: KeyMaterial, sigAlg: String? = null) {
        val args = mutableListOf(
            jdkTool("jarsigner"),
            "-keystore", material.keystoreFile.absolutePath,
            "-storepass", material.password,
            "-keypass", material.password,
            "-digestalg", "SHA-256"
        )
        if (sigAlg != null) {
            args.addAll(listOf("-sigalg", sigAlg))
        }
        args.add(jarFile.absolutePath)
        args.add(material.alias)
        runTool(*args.toTypedArray())
    }

    private fun appendUnsignedEntryToJar(sourceJar: File, destJar: File, entryName: String, content: ByteArray) {
        JarFile(sourceJar).use { inputJar ->
            JarOutputStream(FileOutputStream(destJar)).use { out ->
                val entries = inputJar.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val copy = JarEntry(entry.name)
                    out.putNextEntry(copy)
                    if (!entry.isDirectory) {
                        inputJar.getInputStream(entry).use { it.copyTo(out) }
                    }
                    out.closeEntry()
                }
                out.putNextEntry(JarEntry(entryName))
                out.write(content)
                out.closeEntry()
            }
        }
    }

    @Test
    fun `verify supports RSA X509 certificates and raw SPKI keys with identical fingerprints`() {
        val rsa = generateKeystoreAndMaterial("rsa", "RSA", 2048)
        val jar = createSampleUnsignedJar("rsa-plugin.jar")
        signJar(jar, rsa, "SHA256withRSA")

        assertTrue(PluginSecurity.verify(jar.absolutePath, rsa.pemCertificate), "PEM X.509 cert should verify RSA JAR")
        assertTrue(PluginSecurity.verify(jar.absolutePath, rsa.rawBase64Certificate), "Raw Base64 X.509 cert should verify RSA JAR")
        assertTrue(PluginSecurity.verify(jar.absolutePath, rsa.pemSpkiPublicKey), "PEM SPKI key should verify RSA JAR")
        assertTrue(PluginSecurity.verify(jar.absolutePath, rsa.rawBase64SpkiPublicKey), "Raw Base64 SPKI key should verify RSA JAR")

        val certFp = PluginSecurity.publicKeyFingerprint(rsa.pemCertificate)
        val spkiFp = PluginSecurity.publicKeyFingerprint(rsa.rawBase64SpkiPublicKey)
        assertNotNull(certFp)
        assertEquals(certFp, spkiFp, "X.509 certificate and raw SPKI for the same public key must share one fingerprint")
    }

    @Test
    fun `verify supports EC X509 certificates and raw SPKI keys plus detached ECDSA signatures`() {
        val ec = generateKeystoreAndMaterial("ec", "EC", 256)
        val jar = createSampleUnsignedJar("ec-plugin.jar")
        signJar(jar, ec, "SHA256withECDSA")

        assertTrue(PluginSecurity.verify(jar.absolutePath, ec.pemCertificate), "PEM X.509 cert should verify EC JAR")
        assertTrue(PluginSecurity.verify(jar.absolutePath, ec.rawBase64SpkiPublicKey), "Raw SPKI key should verify EC JAR")

        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(256)
        val kp = kpg.generateKeyPair()
        val payload = "ec-detached-hash-value"
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(kp.private)
        sig.update(payload.toByteArray(Charsets.UTF_8))
        val sigB64 = Base64.getEncoder().encodeToString(sig.sign())
        val pubB64 = Base64.getEncoder().encodeToString(kp.public.encoded)

        assertTrue(PluginSecurity.verifyDetached(payload, sigB64, pubB64))
        assertFalse(PluginSecurity.verifyDetached("tampered", sigB64, pubB64))
    }

    @Test
    fun `verify supports Ed25519 X509 certificates and raw SPKI keys plus detached Ed25519 signatures`() {
        val ed = generateKeystoreAndMaterial("ed25519", "Ed25519")
        val jar = createSampleUnsignedJar("ed25519-plugin.jar")
        signJar(jar, ed)

        assertTrue(PluginSecurity.verify(jar.absolutePath, ed.pemCertificate), "PEM X.509 cert should verify Ed25519 JAR")
        assertTrue(PluginSecurity.verify(jar.absolutePath, ed.rawBase64SpkiPublicKey), "Raw SPKI key should verify Ed25519 JAR")

        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val kp = kpg.generateKeyPair()
        val payload = "ed25519-detached-hash-value"
        val sig = Signature.getInstance("Ed25519")
        sig.initSign(kp.private)
        sig.update(payload.toByteArray(Charsets.UTF_8))
        val sigB64 = Base64.getEncoder().encodeToString(sig.sign())
        val pubB64 = Base64.getEncoder().encodeToString(kp.public.encoded)

        assertTrue(PluginSecurity.verifyDetached(payload, sigB64, pubB64))
        assertFalse(PluginSecurity.verifyDetached("tampered", sigB64, pubB64))
    }

    @Test
    fun `verify rejects unsigned nested META-INF signature-extension entries`() {
        val rsa = generateKeystoreAndMaterial("nested", "RSA", 2048)
        val signedJar = createSampleUnsignedJar("valid-signed.jar")
        signJar(signedJar, rsa, "SHA256withRSA")
        assertTrue(PluginSecurity.verify(signedJar.absolutePath, rsa.rawBase64SpkiPublicKey))

        val nestedRsaJar = File(tempDir, "nested-rsa-injected.jar")
        appendUnsignedEntryToJar(
            sourceJar = signedJar,
            destJar = nestedRsaJar,
            entryName = "META-INF/sub/x.RSA",
            content = "unsigned-hidden-payload".toByteArray()
        )
        assertFalse(
            PluginSecurity.verify(nestedRsaJar.absolutePath, rsa.rawBase64SpkiPublicKey),
            "Nested unsigned META-INF/sub/x.RSA must NOT be exempted from signature verification"
        )

        val nestedSfJar = File(tempDir, "nested-sf-injected.jar")
        appendUnsignedEntryToJar(
            sourceJar = signedJar,
            destJar = nestedSfJar,
            entryName = "META-INF/a/b/evil.SF",
            content = "unsigned-hidden-sf".toByteArray()
        )
        assertFalse(
            PluginSecurity.verify(nestedSfJar.absolutePath, rsa.rawBase64SpkiPublicKey),
            "Nested unsigned META-INF/a/b/evil.SF must NOT be exempted from signature verification"
        )
    }

    @Test
    fun `stageVerifiedReadOnlyJar creates read-only private copy with matching digest and rejects tampered JARs`() {
        val rsa = generateKeystoreAndMaterial("stage", "RSA", 2048)
        val signedJar = createSampleUnsignedJar("staged-signed.jar")
        signJar(signedJar, rsa, "SHA256withRSA")

        val expectedDigest = PluginSecurity.computeFileSha256(signedJar.absolutePath)
        assertNotNull(expectedDigest)

        val staged = PluginSecurity.stageVerifiedReadOnlyJar(signedJar.absolutePath, rsa.pemCertificate)
        assertNotNull(staged, "Valid signed JAR should stage successfully")
        try {
            assertEquals(expectedDigest, staged.sha256)
            val stagedFile = File(staged.stagedJarPath)
            assertTrue(stagedFile.exists())
            assertFalse(stagedFile.canWrite(), "Staged verified JAR must be marked read-only")
            assertFalse(
                stagedFile.canonicalPath == signedJar.canonicalPath,
                "Staged JAR must be an isolated private copy"
            )
        } finally {
            deleteFileOrDirectoryQuietly(File(staged.stagedJarPath).parent)
        }

        // Tampered JAR (wrong key) must fail and not return a staged file
        val otherRsa = generateKeystoreAndMaterial("other", "RSA", 2048)
        val rejected = PluginSecurity.stageVerifiedReadOnlyJar(signedJar.absolutePath, otherRsa.pemCertificate)
        assertNull(rejected, "JAR signed by untrusted key must not stage")
    }

    /**
     * Crafts a valid binary ZIP/JAR containing two Central Directory entries with the exact same
     * [targetEntryName] (either pointing to an appended local entry with [duplicatePayload], or
     * duplicating the existing signed Central Directory record verbatim when [duplicatePayload] is null).
     */
    private fun createBinaryDuplicateZipEntryJar(
        sourceJar: File,
        destJar: File,
        targetEntryName: String,
        duplicatePayload: ByteArray?
    ) {
        val raw = sourceJar.readBytes()
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)

        // Locate End of Central Directory (0x06054b50) scanning backward from end of file.
        var eocdOffset = -1
        for (i in raw.size - 22 downTo 0) {
            if (buf.getInt(i) == 0x06054b50) {
                eocdOffset = i
                break
            }
        }
        assertTrue(eocdOffset >= 0, "Could not locate ZIP EOCD record in ${sourceJar.name}")

        val oldDiskEntries = buf.getShort(eocdOffset + 8).toInt() and 0xFFFF
        val oldTotalEntries = buf.getShort(eocdOffset + 10).toInt() and 0xFFFF
        val oldCdSize = buf.getInt(eocdOffset + 12)
        val oldCdOffset = buf.getInt(eocdOffset + 16)
        val commentLen = buf.getShort(eocdOffset + 20).toInt() and 0xFFFF
        val commentBytes = raw.copyOfRange(eocdOffset + 22, eocdOffset + 22 + commentLen)

        val localPart = raw.copyOfRange(0, oldCdOffset)
        val existingCdBytes = raw.copyOfRange(oldCdOffset, oldCdOffset + oldCdSize)

        val newLocalBlock: ByteArray
        val appendedCdRecord: ByteArray
        if (duplicatePayload != null) {
            val nameBytes = targetEntryName.toByteArray(Charsets.UTF_8)
            val crc = CRC32().apply { update(duplicatePayload) }.value.toInt()
            val localHeaderOffset = oldCdOffset

            // Build Local File Header (30 bytes + name) + uncompressed payload
            val localOut = ByteArrayOutputStream()
            val lfh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x04034b50) // Local file header signature
                putShort(20) // Version needed to extract
                putShort(0) // Flags
                putShort(0) // Method = STORED
                putShort(0) // Mod time
                putShort(0) // Mod date
                putInt(crc)
                putInt(duplicatePayload.size)
                putInt(duplicatePayload.size)
                putShort(nameBytes.size.toShort())
                putShort(0) // Extra length
            }
            localOut.write(lfh.array())
            localOut.write(nameBytes)
            localOut.write(duplicatePayload)
            newLocalBlock = localOut.toByteArray()

            // Build Central Directory File Header (46 bytes + name)
            val cdOut = ByteArrayOutputStream()
            val cdh = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x02014b50) // Central directory header signature
                putShort(20) // Version made by
                putShort(20) // Version needed
                putShort(0) // Flags
                putShort(0) // Method = STORED
                putShort(0) // Mod time
                putShort(0) // Mod date
                putInt(crc)
                putInt(duplicatePayload.size)
                putInt(duplicatePayload.size)
                putShort(nameBytes.size.toShort())
                putShort(0) // Extra length
                putShort(0) // Comment length
                putShort(0) // Disk start
                putShort(0) // Internal attrs
                putInt(0) // External attrs
                putInt(localHeaderOffset)
            }
            cdOut.write(cdh.array())
            cdOut.write(nameBytes)
            appendedCdRecord = cdOut.toByteArray()
        } else {
            // Find the exact existing Central Directory header for targetEntryName and duplicate it verbatim
            var cursor = oldCdOffset
            var matchedRecord: ByteArray? = null
            while (cursor < oldCdOffset + oldCdSize) {
                assertEquals(0x02014b50, buf.getInt(cursor), "Expected CD header signature at offset $cursor")
                val nameLen = buf.getShort(cursor + 28).toInt() and 0xFFFF
                val extraLen = buf.getShort(cursor + 30).toInt() and 0xFFFF
                val entryCommentLen = buf.getShort(cursor + 32).toInt() and 0xFFFF
                val recordLen = 46 + nameLen + extraLen + entryCommentLen
                val entryName = String(raw, cursor + 46, nameLen, Charsets.UTF_8)
                if (entryName == targetEntryName) {
                    matchedRecord = raw.copyOfRange(cursor, cursor + recordLen)
                    break
                }
                cursor += recordLen
            }
            assertNotNull(matchedRecord, "Could not find Central Directory record for '$targetEntryName'")
            newLocalBlock = ByteArray(0)
            appendedCdRecord = matchedRecord
        }

        val newCdOffset = oldCdOffset + newLocalBlock.size
        val newCdSize = oldCdSize + appendedCdRecord.size
        val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x06054b50)
            putShort(0)
            putShort(0)
            putShort((oldDiskEntries + 1).toShort())
            putShort((oldTotalEntries + 1).toShort())
            putInt(newCdSize)
            putInt(newCdOffset)
            putShort(commentLen.toShort())
        }.array()

        FileOutputStream(destJar).use { out ->
            out.write(localPart)
            out.write(newLocalBlock)
            out.write(existingCdBytes)
            out.write(appendedCdRecord)
            out.write(eocd)
            out.write(commentBytes)
        }
    }

    @Test
    fun `verify rejects real binary signed JAR containing duplicate Central Directory entries`() {
        val rsa = generateKeystoreAndMaterial("dupzip", "RSA", 2048)
        val signedJar = createSampleUnsignedJar("dup-base-signed.jar")
        signJar(signedJar, rsa, "SHA256withRSA")
        assertTrue(PluginSecurity.verify(signedJar.absolutePath, rsa.rawBase64SpkiPublicKey))

        // Case 1: Signed entry first, malicious unsigned duplicate entry second in Central Directory
        val dupWithEvilPayload = File(tempDir, "dup-evil-payload.jar")
        createBinaryDuplicateZipEntryJar(
            sourceJar = signedJar,
            destJar = dupWithEvilPayload,
            targetEntryName = "org/test/Payload.txt",
            duplicatePayload = "evil-shadowed-payload".toByteArray(Charsets.UTF_8)
        )
        val evilDupCount = JarFile(dupWithEvilPayload, false).use { jf ->
            jf.entries().asSequence().count { it.name == "org/test/Payload.txt" }
        }
        assertEquals(2, evilDupCount, "Binary JAR must validly contain two CD entries named org/test/Payload.txt")
        assertFalse(
            PluginSecurity.verify(dupWithEvilPayload.absolutePath, rsa.rawBase64SpkiPublicKey),
            "PluginSecurity.verify() must reject a signed JAR with a duplicate evil Central Directory entry"
        )

        // Case 2: Verbatim duplicate Central Directory entry pointing to the exact same signed Local File Header
        val dupVerbatimCd = File(tempDir, "dup-verbatim-cd.jar")
        createBinaryDuplicateZipEntryJar(
            sourceJar = signedJar,
            destJar = dupVerbatimCd,
            targetEntryName = "org/test/Payload.txt",
            duplicatePayload = null
        )
        val verbatimDupCount = JarFile(dupVerbatimCd, false).use { jf ->
            jf.entries().asSequence().count { it.name == "org/test/Payload.txt" }
        }
        assertEquals(2, verbatimDupCount, "Binary JAR must validly contain two identical CD entries for org/test/Payload.txt")
        assertFalse(
            PluginSecurity.verify(dupVerbatimCd.absolutePath, rsa.rawBase64SpkiPublicKey),
            "PluginSecurity.verify() must reject a signed JAR even when the duplicate CD entry points to signed bytes"
        )
    }

    @Test
    fun `isBlockedNetworkAddress resolves trailing-dot IPv4 literals directly without DNS fallback`() {
        // Private / loopback / link-local trailing-dot literals must be blocked directly
        assertTrue(isBlockedNetworkAddress("127.0.0.1."))
        assertTrue(isBlockedNetworkAddress("2130706433."))
        assertTrue(isBlockedNetworkAddress("0x7f000001."))
        assertTrue(isBlockedNetworkAddress("10.0.0.1."))
        assertTrue(isBlockedNetworkAddress("169.254.169.254."))

        // Public IPv4 trailing-dot literals must return false directly (falling through to DNS would fail & return true)
        assertFalse(isBlockedNetworkAddress("93.184.216.34."))
        assertFalse(isBlockedNetworkAddress("8.8.8.8."))

        // Malformed dot-only or double-trailing-dot forms must fail closed
        assertTrue(isBlockedNetworkAddress("."))
        assertTrue(isBlockedNetworkAddress("..."))
        assertTrue(isBlockedNetworkAddress("93.184.216.34.."))
    }

    @Test
    fun `getOrCreateNoRedirectHttpClient evicts on close and never caches already-closed base clients`() {
        // 1. Active base client is cached, reused, and evicted cleanly on close
        val activeBase = HttpClient(MockEngine { respond("ok", HttpStatusCode.OK) })
        val derived1 = getOrCreateNoRedirectHttpClient(activeBase)
        val derived2 = getOrCreateNoRedirectHttpClient(activeBase)
        assertSame(derived1, derived2, "Active base client should reuse the same derived no-redirect client")
        assertTrue(derived1.coroutineContext[Job]?.isActive == true)
        assertTrue(isNoRedirectClientCached(activeBase))

        activeBase.close()
        assertFalse(isNoRedirectClientCached(activeBase), "Closing active base client must evict its cached entry")
        assertFalse(derived1.coroutineContext[Job]?.isActive == true, "Derived client must be closed when base client closes")

        // 2. Already-closed base client must never leave a closed derived client cached
        val alreadyClosedBase = HttpClient(MockEngine { respond("ok", HttpStatusCode.OK) })
        alreadyClosedBase.close()
        assertFalse(alreadyClosedBase.coroutineContext[Job]?.isActive == true)

        val derivedClosed = getOrCreateNoRedirectHttpClient(alreadyClosedBase)
        assertFalse(
            isNoRedirectClientCached(alreadyClosedBase),
            "Already-closed baseClient must NOT leave a closed entry in noRedirectClientCache"
        )
        assertFalse(
            derivedClosed.coroutineContext[Job]?.isActive == true,
            "Derived client created from an already-closed baseClient must be closed"
        )
    }

    @Test
    fun `verify rejects signed JAR with unsigned payload bytes hidden inside a directory entry`() {
        val rsa = generateKeystoreAndMaterial("dirpayload", "RSA", 2048)
        val signedJar = createSampleUnsignedJar("dirpayload-base.jar")
        signJar(signedJar, rsa, "SHA256withRSA")
        assertTrue(PluginSecurity.verify(signedJar.absolutePath, rsa.rawBase64SpkiPublicKey))

        val dirPayloadJar = File(tempDir, "dirpayload-injected.jar")
        appendUnsignedEntryToJar(
            sourceJar = signedJar,
            destJar = dirPayloadJar,
            entryName = "org/evil/hidden/",
            content = "UNSIGNED_PAYLOAD_IN_DIRECTORY_ENTRY".toByteArray(Charsets.UTF_8)
        )
        assertFalse(
            PluginSecurity.verify(dirPayloadJar.absolutePath, rsa.rawBase64SpkiPublicKey),
            "Signed JAR with non-empty unsigned bytes in a directory entry MUST be rejected"
        )
    }

    @Test
    fun `verify rejects orphan bogus case-duplicate META-INF signature entries and case-variant MANIFEST`() {
        val rsa = generateKeystoreAndMaterial("orphansig", "RSA", 2048)
        val signedJar = createSampleUnsignedJar("orphansig-base.jar")
        signJar(signedJar, rsa, "SHA256withRSA")
        assertTrue(PluginSecurity.verify(signedJar.absolutePath, rsa.rawBase64SpkiPublicKey))

        val sigBaseName = JarFile(signedJar, false).use { jf ->
            jf.entries().asSequence()
                .map { it.name }
                .first { it.startsWith("META-INF/", ignoreCase = true) && it.endsWith(".SF", ignoreCase = true) }
                .substringAfter("META-INF/")
                .substringBeforeLast(".")
        }

        // 1. Orphan top-level .RSA with no matching .SF carrying unsigned attacker bytes
        val orphanRsaJar = File(tempDir, "orphan-rsa.jar")
        appendUnsignedEntryToJar(
            sourceJar = signedJar,
            destJar = orphanRsaJar,
            entryName = "META-INF/evil.RSA",
            content = "EVIL_UNSIGNED_RSA_PAYLOAD".toByteArray(Charsets.UTF_8)
        )
        assertFalse(
            PluginSecurity.verify(orphanRsaJar.absolutePath, rsa.rawBase64SpkiPublicKey),
            "Orphan top-level META-INF/evil.RSA without matching .SF MUST be rejected"
        )

        // 2. Orphan top-level .SF with no matching signature block
        val orphanSfJar = File(tempDir, "orphan-sf.jar")
        appendUnsignedEntryToJar(
            sourceJar = signedJar,
            destJar = orphanSfJar,
            entryName = "META-INF/evil.SF",
            content = "EVIL_UNSIGNED_SF_PAYLOAD".toByteArray(Charsets.UTF_8)
        )
        assertFalse(
            PluginSecurity.verify(orphanSfJar.absolutePath, rsa.rawBase64SpkiPublicKey),
            "Orphan top-level META-INF/evil.SF without matching block file MUST be rejected"
        )

        // 3. Bogus second block file sharing the real signature base name (e.g. META-INF/<BASE>.EC alongside .RSA)
        val bogusSiblingBlockJar = File(tempDir, "bogus-sibling-block.jar")
        appendUnsignedEntryToJar(
            sourceJar = signedJar,
            destJar = bogusSiblingBlockJar,
            entryName = "META-INF/$sigBaseName.EC",
            content = "BOGUS_UNSIGNED_EC_PAYLOAD".toByteArray(Charsets.UTF_8)
        )
        assertFalse(
            PluginSecurity.verify(bogusSiblingBlockJar.absolutePath, rsa.rawBase64SpkiPublicKey),
            "Bogus sibling signature block META-INF/$sigBaseName.EC MUST be rejected"
        )

        // 4. Case-variant duplicate signature entry (meta-inf/<base>.rsa)
        val caseDupSigJar = File(tempDir, "case-dup-sig.jar")
        appendUnsignedEntryToJar(
            sourceJar = signedJar,
            destJar = caseDupSigJar,
            entryName = "meta-inf/${sigBaseName.lowercase()}.rsa",
            content = "CASE_VARIANT_DUPLICATE_RSA".toByteArray(Charsets.UTF_8)
        )
        assertFalse(
            PluginSecurity.verify(caseDupSigJar.absolutePath, rsa.rawBase64SpkiPublicKey),
            "Case-variant duplicate signature entry under META-INF MUST be rejected"
        )

        // 5. Case-variant duplicate META-INF/manifest.mf
        val caseVariantManifestJar = File(tempDir, "case-variant-manifest.jar")
        appendUnsignedEntryToJar(
            sourceJar = signedJar,
            destJar = caseVariantManifestJar,
            entryName = "META-INF/manifest.mf",
            content = "Manifest-Version: 1.0\r\n\r\n".toByteArray(Charsets.UTF_8)
        )
        assertFalse(
            PluginSecurity.verify(caseVariantManifestJar.absolutePath, rsa.rawBase64SpkiPublicKey),
            "Case-variant duplicate META-INF/manifest.mf MUST be rejected"
        )

        // 6. Paired bogus META-INF/EVIL.SF + META-INF/EVIL.RSA containing arbitrary unsigned bytes
        val bogusPairStep1 = File(tempDir, "bogus-pair-1.jar")
        val bogusPairJar = File(tempDir, "bogus-pair.jar")
        appendUnsignedEntryToJar(
            sourceJar = signedJar,
            destJar = bogusPairStep1,
            entryName = "META-INF/EVIL.SF",
            content = "UNSIGNED_ARBITRARY_SF_DATA".toByteArray(Charsets.UTF_8)
        )
        appendUnsignedEntryToJar(
            sourceJar = bogusPairStep1,
            destJar = bogusPairJar,
            entryName = "META-INF/EVIL.RSA",
            content = "UNSIGNED_ARBITRARY_RSA_DATA".toByteArray(Charsets.UTF_8)
        )
        assertFalse(
            PluginSecurity.verify(bogusPairJar.absolutePath, rsa.rawBase64SpkiPublicKey),
            "Paired bogus META-INF/EVIL.SF + META-INF/EVIL.RSA carrying unsigned bytes MUST be rejected"
        )

        // 7. Attacker co-signing an already-signed JAR with an untrusted key must also be rejected
        val attackerRsa = generateKeystoreAndMaterial("attacker-cosign", "RSA", 2048)
        val coSignedJar = File(tempDir, "cosigned-untrusted.jar")
        signedJar.copyTo(coSignedJar, overwrite = true)
        signJar(coSignedJar, attackerRsa, "SHA256withRSA")
        assertFalse(
            PluginSecurity.verify(coSignedJar.absolutePath, rsa.rawBase64SpkiPublicKey),
            "JAR co-signed with an additional untrusted signature pair MUST be rejected"
        )
    }

    @Test
    fun `parseIpLiteral rejects malformed double-trailing-dot IPv4 literals`() {
        assertEquals("93.184.216.34", parseIpLiteral("93.184.216.34."))
        assertEquals("127.0.0.1", parseIpLiteral("127.0.0.1."))
        assertNull(parseIpLiteral("93.184.216.34.."), "Double trailing dot must not parse as valid IP literal")
        assertNull(parseIpLiteral("127.0.0.1.."), "Double trailing dot must not parse as valid IP literal")
    }
}
