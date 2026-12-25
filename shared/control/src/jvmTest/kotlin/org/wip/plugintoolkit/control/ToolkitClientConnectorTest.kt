package org.wip.plugintoolkit.control

import kotlinx.coroutines.test.runTest
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.PortableSystemConfig
import org.wip.plugintoolkit.core.utils.AppLockManager
import org.wip.plugintoolkit.core.utils.LockOwnerType
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ToolkitClientConnectorTest {

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("ptk_connector_test").toFile()
    }

    @AfterTest
    fun tearDown() {
        AppLockManager.setJsonRpcHandler(null)
        AppLockManager.releaseLock()
        tempDir.deleteRecursively()
    }

    @Test
    fun testAttachOnlyFailsWhenNoInstanceRunning() = runTest {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val ex = assertFailsWith<ToolkitException> {
            ToolkitClientConnector.connect(
                ConnectionOptions(
                    systemConfig = config,
                    mode = ConnectionMode.ATTACH_ONLY,
                    initProfile = StandaloneInitProfile.MINIMAL
                )
            )
        }
        assertEquals(ToolkitErrorCode.IPC_ERROR, ex.code)
    }

    @Test
    fun testAutoModeStartsStandaloneAndSecondClientAttachesOverIpc() = runTest {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val primary = ToolkitClientConnector.connect(
            ConnectionOptions(
                systemConfig = config,
                mode = ConnectionMode.AUTO,
                initProfile = StandaloneInitProfile.MINIMAL,
                safeMode = true
            )
        )
        try {
            assertFalse(primary.isAttached)
            assertEquals(LockOwnerType.CLI, primary.hostOwnerType)

            val secondary = ToolkitClientConnector.connect(
                ConnectionOptions(
                    systemConfig = config,
                    mode = ConnectionMode.AUTO,
                    initProfile = StandaloneInitProfile.MINIMAL
                )
            )
            try {
                assertTrue(secondary.isAttached)
                assertEquals(LockOwnerType.CLI, secondary.hostOwnerType)
                val status = secondary.client.getSystemStatus()
                assertTrue(status.isPortable)
                assertEquals("CLI", status.ownerType)
            } finally {
                secondary.closeAsync()
            }
        } finally {
            primary.closeAsync()
        }

        assertFalse(AppLockManager.isLockAcquired())
    }
}
