package org.wip.plugintoolkit.features.job.logic

import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.FileAccess
import org.wip.plugintoolkit.api.ParameterMetadata
import org.wip.plugintoolkit.api.ParameterRole
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.api.SemanticType
import org.wip.plugintoolkit.features.settings.model.FileAccessMode
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JobWorkerUtilsTest {

    private fun createMockManifest(
        capabilities: List<Capability>
    ): PluginManifest {
        return PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo("test", "Test Plugin", "1.0", "Author"),
            requirements = Requirements(minMemoryMb = 100, minExecutionTimeMs = 100),
            capabilities = capabilities,
            settings = emptyMap(),
            actions = emptyList()
        )
    }

    @Test
    fun testResolveFileAccess_AllowedPathsExtraction() {
        val cap = Capability(
            name = "testCap",
            description = "Test",
            returnType = DataType.Primitive(PrimitiveType.UNIT),
            parameters = mapOf(
                "inFile" to ParameterMetadata(
                    description = "Input File",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    role = ParameterRole.INPUT_LOCATION,
                    semanticTypes = listOf(SemanticType("file", "input", null))
                ),
                "normalParam" to ParameterMetadata(
                    description = "Normal Param",
                    type = DataType.Primitive(PrimitiveType.STRING)
                )
            )
        )
        val manifest = createMockManifest(listOf(cap))

        val parameters = mutableMapOf<String, JsonElement>(
            "inFile" to JsonPrimitive("/safe/path/file.txt"),
            "normalParam" to JsonPrimitive("just text")
        )

        val (allowedPaths, isDestructive) = resolveFileAccess(manifest, "testCap", parameters)

        assertEquals(1, allowedPaths.size)
        assertEquals("/safe/path/file.txt", allowedPaths[0])
        assertFalse(isDestructive)
    }

    @Test
    fun testResolveFileAccess_AutoRouteToSandbox() {
        val cap = Capability(
            name = "processData",
            description = "Test",
            returnType = DataType.Primitive(PrimitiveType.UNIT),
            parameters = mapOf(
                "outFile" to ParameterMetadata(
                    description = "Output File",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    role = ParameterRole.OUTPUT_LOCATION,
                    semanticTypes = listOf(SemanticType("file", "output", null))
                )
            ),
            fileAccess = FileAccess(writesFiles = true)
        )
        val manifest = createMockManifest(listOf(cap))

        val parameters = mutableMapOf<String, JsonElement>() // Empty parameters!

        val sandboxPath = "/appData/jobs/123/sandbox/node_1"
        val normalizedSandboxPath = Path(sandboxPath).toString()
        val (allowedPaths, _) = resolveFileAccess(
            manifest = manifest,
            capabilityName = "processData",
            parameters = parameters,
            sandboxPath = sandboxPath,
            appDataDir = "/appData"
        )

        // It should have generated a path in the sandbox
        val generatedPath = parameters["outFile"]?.let { if (it is JsonPrimitive) it.content else null }
        assertTrue(generatedPath != null)
        assertTrue(generatedPath.startsWith(normalizedSandboxPath))
        assertTrue(generatedPath.endsWith(".tmp"))

        // And it should have added it to allowedPaths even though /appData itself is protected
        assertEquals(1, allowedPaths.size)
        assertEquals(generatedPath, allowedPaths[0])
    }

    @Test
    fun testResolveFileAccess_IsDestructive() {
        val cap = Capability(
            name = "deleteData",
            description = "Test",
            returnType = DataType.Primitive(PrimitiveType.UNIT),
            parameters = emptyMap(),
            fileAccess = FileAccess(isDestructive = true)
        )
        val manifest = createMockManifest(listOf(cap))

        val parameters = mutableMapOf<String, JsonElement>()

        val (_, isDestructive) = resolveFileAccess(manifest, "deleteData", parameters)

        assertTrue(isDestructive)
    }

    @Test
    fun testResolveFileAccess_AutogeneratedPatternWithinInputDir() {
        val cap = Capability(
            name = "processData",
            description = "Test",
            returnType = DataType.Primitive(PrimitiveType.UNIT),
            parameters = mapOf(
                "inputPath" to ParameterMetadata(
                    description = "Input File",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    role = ParameterRole.INPUT_LOCATION,
                    semanticTypes = listOf(SemanticType("file", "input", null))
                ),
                "outputPath" to ParameterMetadata(
                    description = "Output File",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    role = ParameterRole.OUTPUT_LOCATION,
                    semanticTypes = listOf(SemanticType("file", "output", null)),
                    autogeneratedPattern = "{inputPath.dir}/sub/out.txt"
                )
            ),
            fileAccess = FileAccess(writesFiles = true)
        )
        val manifest = createMockManifest(listOf(cap))

        val parameters = mutableMapOf<String, JsonElement>(
            "inputPath" to JsonPrimitive("/test/folder/input.txt")
        )

        val (allowedPaths, _) = resolveFileAccess(manifest, "processData", parameters)

        val generatedPath = parameters["outputPath"]?.let { if (it is JsonPrimitive) it.content else null }
        assertEquals("/test/folder/sub/out.txt", generatedPath)
        assertTrue(allowedPaths.contains("/test/folder/sub/out.txt"))
        assertTrue(allowedPaths.contains("/test/folder/input.txt"))
    }

    @Test
    fun testResolveFileAccess_AutogeneratedPatternWithinSandbox() {
        val cap = Capability(
            name = "processData",
            description = "Test",
            returnType = DataType.Primitive(PrimitiveType.UNIT),
            parameters = mapOf(
                "outputPath" to ParameterMetadata(
                    description = "Output File",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    role = ParameterRole.OUTPUT_LOCATION,
                    autogeneratedPattern = "{output_folder}/generated.json"
                )
            )
        )
        val manifest = createMockManifest(listOf(cap))
        val parameters = mutableMapOf<String, JsonElement>()
        val sandboxPath = "/appData/jobs/job-1/sandbox/node_0"

        val (allowedPaths, _) = resolveFileAccess(
            manifest = manifest,
            capabilityName = "processData",
            parameters = parameters,
            sandboxPath = sandboxPath,
            appDataDir = "/appData"
        )

        assertEquals("/appData/jobs/job-1/sandbox/node_0/generated.json", (parameters["outputPath"] as JsonPrimitive).content)
        assertEquals(listOf("/appData/jobs/job-1/sandbox/node_0/generated.json"), allowedPaths)
    }

    @Test
    fun testResolveFileAccess_BlocksAutogeneratedUpwardTraversal() {
        val escapePatterns = listOf(
            "{inputPath}/../../out.txt",
            "{inputPath.dir}/../escape.txt",
            "{output_folder}/../outside.txt",
            "{inputPath.dir}/sub/../../escape.txt"
        )

        for (pattern in escapePatterns) {
            val cap = Capability(
                name = "processData",
                description = "Test",
                returnType = DataType.Primitive(PrimitiveType.UNIT),
                parameters = mapOf(
                    "inputPath" to ParameterMetadata(
                        description = "Input File",
                        type = DataType.Primitive(PrimitiveType.STRING),
                        role = ParameterRole.INPUT_LOCATION
                    ),
                    "outputPath" to ParameterMetadata(
                        description = "Output File",
                        type = DataType.Primitive(PrimitiveType.STRING),
                        role = ParameterRole.OUTPUT_LOCATION,
                        autogeneratedPattern = pattern
                    )
                )
            )
            val manifest = createMockManifest(listOf(cap))
            val parameters = mutableMapOf<String, JsonElement>(
                "inputPath" to JsonPrimitive("/test/folder/input.txt")
            )

            assertFailsWith<SecurityException>("Expected SecurityException for traversal pattern: $pattern") {
                resolveFileAccess(
                    manifest = manifest,
                    capabilityName = "processData",
                    parameters = parameters,
                    sandboxPath = "/appData/jobs/1/sandbox/node_0"
                )
            }
            assertNull(parameters["outputPath"], "Escaped path must never be injected into parameters for pattern: $pattern")
        }
    }

    @Test
    fun testResolveFileAccess_BlocksLiteralAbsoluteAutogeneratedPatterns() {
        val literalAbsolutePatterns = listOf(
            "/etc/passwd",
            "/tmp/evil_{inputPath.name}",
            "C:\\Windows\\System32\\evil.dll",
            "C:/Users/victim/settings.json",
            "\\\\attacker-server\\share\\payload.bin",
            "C:drive_relative.txt"
        )

        for (pattern in literalAbsolutePatterns) {
            val cap = Capability(
                name = "processData",
                description = "Test",
                returnType = DataType.Primitive(PrimitiveType.UNIT),
                parameters = mapOf(
                    "inputPath" to ParameterMetadata(
                        description = "Input File",
                        type = DataType.Primitive(PrimitiveType.STRING),
                        role = ParameterRole.INPUT_LOCATION
                    ),
                    "outputPath" to ParameterMetadata(
                        description = "Output File",
                        type = DataType.Primitive(PrimitiveType.STRING),
                        role = ParameterRole.OUTPUT_LOCATION,
                        autogeneratedPattern = pattern
                    )
                )
            )
            val manifest = createMockManifest(listOf(cap))
            val parameters = mutableMapOf<String, JsonElement>(
                "inputPath" to JsonPrimitive("/test/folder/input.txt")
            )

            assertFailsWith<SecurityException>("Expected SecurityException for literal absolute pattern: $pattern") {
                resolveFileAccess(
                    manifest = manifest,
                    capabilityName = "processData",
                    parameters = parameters,
                    sandboxPath = "/appData/jobs/1/sandbox/node_0"
                )
            }
            assertNull(parameters["outputPath"])
        }
    }

    @Test
    fun testResolveFileAccess_BlocksNonInputParamTargetInjection() {
        val cap = Capability(
            name = "processData",
            description = "Test",
            returnType = DataType.Primitive(PrimitiveType.UNIT),
            parameters = mapOf(
                "untrustedParam" to ParameterMetadata(
                    description = "Normal text param",
                    type = DataType.Primitive(PrimitiveType.STRING)
                ),
                "outputPath" to ParameterMetadata(
                    description = "Output File",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    role = ParameterRole.OUTPUT_LOCATION,
                    autogeneratedPattern = "{untrustedParam}/hijack.txt"
                )
            )
        )
        val manifest = createMockManifest(listOf(cap))
        val parameters = mutableMapOf<String, JsonElement>(
            "untrustedParam" to JsonPrimitive("/some/other/host/dir")
        )

        assertFailsWith<SecurityException> {
            resolveFileAccess(
                manifest = manifest,
                capabilityName = "processData",
                parameters = parameters,
                sandboxPath = "/appData/jobs/1/sandbox/node_0"
            )
        }
        assertNull(parameters["outputPath"])
    }

    @Test
    fun testSystemPathSecurity_CustomBlacklistUnionsWithBuiltins() {
        val customBlacklist = listOf("/custom/blocked/dir")

        // Custom entry is denied
        assertFalse(
            SystemPathSecurity.isPathAllowed(
                "/custom/blocked/dir/secret.txt",
                mode = FileAccessMode.Blacklist,
                customBlacklist = customBlacklist
            )
        )

        // Built-in entries MUST STILL be denied (union, never replace!)
        assertFalse(
            SystemPathSecurity.isPathAllowed(
                "/etc/passwd",
                mode = FileAccessMode.Blacklist,
                customBlacklist = customBlacklist
            ),
            "Built-in /etc must remain blocked when customBlacklist is set"
        )
        assertFalse(
            SystemPathSecurity.isPathAllowed(
                "C:\\Windows\\System32\\cmd.exe",
                mode = FileAccessMode.Blacklist,
                customBlacklist = customBlacklist
            ),
            "Built-in C:\\Windows must remain blocked when customBlacklist is set"
        )
        assertFalse(
            SystemPathSecurity.isPathAllowed(
                "/System/Library/CoreServices/Finder.app",
                mode = FileAccessMode.Blacklist,
                customBlacklist = customBlacklist
            ),
            "macOS /System must remain blocked when customBlacklist is set"
        )
        assertFalse(
            SystemPathSecurity.isPathAllowed(
                "/Library/Preferences/com.apple.loginwindow.plist",
                mode = FileAccessMode.Blacklist,
                customBlacklist = customBlacklist
            ),
            "macOS /Library must remain blocked when customBlacklist is set"
        )
    }

    @Test
    fun testSystemPathSecurity_AutoBlacklistsAppDataAndSensitiveUserDirs() {
        val tempRoot = Files.createTempDirectory("ptk_sec_test_").toFile()
        try {
            val fakeAppData = File(tempRoot, "PluginToolkitData").apply { mkdirs() }
            val settingsFile = File(fakeAppData, "settings.json")
            val sandboxDir = File(fakeAppData, "jobs/job-1/sandbox/node_0")
            val sandboxFile = File(sandboxDir, "out.tmp")
            val otherJobFile = File(fakeAppData, "jobs/job-2/sandbox/secret.tmp")

            assertFalse(
                SystemPathSecurity.isPathAllowed(
                    pathStr = settingsFile.absolutePath,
                    mode = FileAccessMode.Blacklist,
                    sandboxPath = sandboxDir.absolutePath,
                    appDataDir = fakeAppData.absolutePath
                ),
                "appDataDir/settings.json must be automatically denied"
            )
            assertFalse(
                SystemPathSecurity.isPathAllowed(
                    pathStr = otherJobFile.absolutePath,
                    mode = FileAccessMode.Blacklist,
                    sandboxPath = sandboxDir.absolutePath,
                    appDataDir = fakeAppData.absolutePath
                ),
                "Other job's sandbox inside appDataDir must be denied"
            )
            assertTrue(
                SystemPathSecurity.isPathAllowed(
                    pathStr = sandboxFile.absolutePath,
                    mode = FileAccessMode.Blacklist,
                    sandboxPath = sandboxDir.absolutePath,
                    appDataDir = fakeAppData.absolutePath
                ),
                "Current job's own sandbox beneath appDataDir must remain allowed"
            )

            val userHome = System.getProperty("user.home")
            if (!userHome.isNullOrBlank()) {
                val sshKey = File(File(userHome, ".ssh"), "id_rsa").absolutePath
                assertFalse(
                    SystemPathSecurity.isPathAllowed(sshKey, mode = FileAccessMode.Blacklist),
                    "~/.ssh must be automatically denied"
                )
            }
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
        }
    }

    @Test
    fun testSystemPathSecurity_WindowsCaseInsensitiveComparisonAndNoPrefixCollision() {
        val tempRoot = Files.createTempDirectory("ptk_case_test_").toFile()
        try {
            val blocked = File(tempRoot, "MixedCaseBlocked")
            val targetDifferentCase = File(tempRoot, "mixedcaseblocked/sub/file.txt").path
            val siblingPrefix = File(tempRoot, "MixedCaseBlocked_Allowed/file.txt").path

            assertFalse(
                SystemPathSecurity.isPathAllowed(
                    pathStr = targetDifferentCase,
                    mode = FileAccessMode.Blacklist,
                    customBlacklist = listOf(blocked.path),
                    ignoreCase = true
                ),
                "Case-insensitive blacklist check must block differing case paths"
            )
            assertTrue(
                SystemPathSecurity.isPathAllowed(
                    pathStr = siblingPrefix,
                    mode = FileAccessMode.Blacklist,
                    customBlacklist = listOf(blocked.path),
                    ignoreCase = true
                ),
                "Sibling directory sharing name prefix must not be falsely blocked"
            )

            // Whitelist case-insensitive check
            assertTrue(
                SystemPathSecurity.isPathAllowed(
                    pathStr = targetDifferentCase,
                    mode = FileAccessMode.Whitelist,
                    customWhitelist = listOf(blocked.path),
                    ignoreCase = true
                ),
                "Case-insensitive whitelist check must allow differing case paths"
            )
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
        }
    }

    @Test
    fun testSystemPathSecurity_BlocksWindowsLoopbackAndAdminShareUncBypasses() {
        val blockedUncPaths = listOf(
            "\\\\localhost\\c\$\\Windows\\win.ini",
            "\\\\127.0.0.1\\c\$\\Windows\\win.ini",
            "\\\\?\\UNC\\localhost\\c\$\\Windows\\win.ini",
            "\\\\fileserver\\ADMIN\$\\evil.dll",
            "\\\\fileserver\\C\$\\Users\\victim\\settings.json",
            "\\\\.\\C:\\Windows\\win.ini"
        )
        for (unc in blockedUncPaths) {
            assertFalse(
                SystemPathSecurity.isPathAllowed(
                    pathStr = unc,
                    mode = FileAccessMode.Blacklist,
                    ignoreCase = true
                ),
                "Windows UNC/device bypass path must be denied in Blacklist mode: $unc"
            )
        }

        // Standard non-admin, non-loopback UNC share should not be misclassified as a local/admin bypass
        assertFalse(
            SystemPathSecurity.isBlockedWindowsUncPath(
                pathStr = "\\\\nas.example\\media\\clip.mp4",
                localComputerName = "MY-WORKSTATION"
            )
        )
        assertTrue(
            SystemPathSecurity.isBlockedWindowsUncPath(
                pathStr = "\\\\MY-WORKSTATION\\share\\secret.txt",
                localComputerName = "MY-WORKSTATION"
            )
        )
    }

    @Test
    fun testResolveFileAccess_BlocksBlacklistedInputBaseAndLeadingEmptyVarAndInputJunction() {
        val tempRoot = Files.createTempDirectory("ptk_rfa_sec_").toFile()
        val inputDir = File(tempRoot, "input_dir").apply { mkdirs() }
        val externalDir = Files.createTempDirectory("ptk_rfa_ext_").toFile()
        val sandboxDir = File(tempRoot, "sandbox").apply { mkdirs() }

        try {
            // 1. Blacklisted INPUT_LOCATION must NOT be trusted as a base dir for autogeneratedPattern
            val capFromBlacklisted = Capability(
                name = "processData",
                description = "Test",
                returnType = DataType.Primitive(PrimitiveType.UNIT),
                parameters = mapOf(
                    "inputPath" to ParameterMetadata(
                        description = "Input File",
                        type = DataType.Primitive(PrimitiveType.STRING),
                        role = ParameterRole.INPUT_LOCATION
                    ),
                    "outputPath" to ParameterMetadata(
                        description = "Output File",
                        type = DataType.Primitive(PrimitiveType.STRING),
                        role = ParameterRole.OUTPUT_LOCATION,
                        autogeneratedPattern = "{inputPath.dir}/evil.txt"
                    )
                )
            )
            val blacklistedParams = mutableMapOf<String, JsonElement>(
                "inputPath" to JsonPrimitive("/etc/passwd")
            )
            assertFailsWith<SecurityException> {
                resolveFileAccess(
                    manifest = createMockManifest(listOf(capFromBlacklisted)),
                    capabilityName = "processData",
                    parameters = blacklistedParams,
                    sandboxPath = sandboxDir.absolutePath
                )
            }
            assertNull(blacklistedParams["outputPath"], "Blacklisted autogenerated output must not be injected")

            // 2. Leading empty variable followed by literal absolute path must be blocked
            val leadingEmptyCap = Capability(
                name = "processData",
                description = "Test",
                returnType = DataType.Primitive(PrimitiveType.UNIT),
                parameters = mapOf(
                    "inputPath" to ParameterMetadata(
                        description = "Input File",
                        type = DataType.Primitive(PrimitiveType.STRING),
                        role = ParameterRole.INPUT_LOCATION
                    ),
                    "outputPath" to ParameterMetadata(
                        description = "Output File",
                        type = DataType.Primitive(PrimitiveType.STRING),
                        role = ParameterRole.OUTPUT_LOCATION,
                        autogeneratedPattern = "{inputPath.ext}/etc/passwd"
                    )
                )
            )
            val emptyExtParams = mutableMapOf<String, JsonElement>(
                "inputPath" to JsonPrimitive(File(inputDir, "noext").absolutePath)
            )
            assertFailsWith<SecurityException> {
                resolveFileAccess(
                    manifest = createMockManifest(listOf(leadingEmptyCap)),
                    capabilityName = "processData",
                    parameters = emptyExtParams,
                    sandboxPath = sandboxDir.absolutePath
                )
            }
            assertNull(emptyExtParams["outputPath"])

            // 3. Symlink/junction inside INPUT_LOCATION folder pointing outside must be blocked
            val inputJunction = File(inputDir, "escape_junc")
            assertTrue(createTestDirLink(inputJunction, externalDir))
            val juncCap = Capability(
                name = "processData",
                description = "Test",
                returnType = DataType.Primitive(PrimitiveType.UNIT),
                parameters = mapOf(
                    "inputPath" to ParameterMetadata(
                        description = "Input File",
                        type = DataType.Primitive(PrimitiveType.STRING),
                        role = ParameterRole.INPUT_LOCATION
                    ),
                    "outputPath" to ParameterMetadata(
                        description = "Output File",
                        type = DataType.Primitive(PrimitiveType.STRING),
                        role = ParameterRole.OUTPUT_LOCATION,
                        autogeneratedPattern = "{inputPath.dir}/escape_junc/pwned.txt"
                    )
                )
            )
            val juncParams = mutableMapOf<String, JsonElement>(
                "inputPath" to JsonPrimitive(File(inputDir, "source.txt").absolutePath)
            )
            assertFailsWith<SecurityException> {
                resolveFileAccess(
                    manifest = createMockManifest(listOf(juncCap)),
                    capabilityName = "processData",
                    parameters = juncParams,
                    sandboxPath = sandboxDir.absolutePath
                )
            }
            assertNull(juncParams["outputPath"])
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
            deleteRecursively(Path(externalDir.absolutePath))
        }
    }
}
