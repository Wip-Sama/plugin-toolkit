package org.wip.plugintoolkit.features.job.logic

import kotlinx.coroutines.test.runTest
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SandboxCleanupManagerTest {

    @Test
    fun testCleanOrphanSandboxesDeletesOnlyInactiveSandboxAndPreservesMetadata() = runTest {
        val manager = SandboxCleanupManager()
        val tempRootDir = Path("build/test_sandboxes_${Random.nextInt(100000)}")
        val jobsDir = Path(tempRootDir, "jobs")

        try {
            if (!SystemFileSystem.exists(jobsDir)) {
                SystemFileSystem.createDirectories(jobsDir)
            }

            val activeJobSandbox = Path(jobsDir, "job-active-1/sandbox")
            val orphanJobDir = Path(jobsDir, "job-orphan-2")
            val orphanJobSandbox = Path(orphanJobDir, "sandbox")
            SystemFileSystem.createDirectories(activeJobSandbox)
            SystemFileSystem.createDirectories(orphanJobSandbox)

            val fileInOrphanSandbox = Path(orphanJobSandbox, "file.txt")
            SystemFileSystem.sink(fileInOrphanSandbox).buffered().use { sink ->
                sink.writeString("test content")
            }
            val metadataFile = Path(orphanJobDir, "metadata.json")
            SystemFileSystem.sink(metadataFile).buffered().use { sink ->
                sink.writeString("""{"id":"job-orphan-2"}""")
            }

            assertTrue(SystemFileSystem.exists(activeJobSandbox))
            assertTrue(SystemFileSystem.exists(orphanJobSandbox))
            assertTrue(SystemFileSystem.exists(metadataFile))

            val activeJobIds = setOf("job-active-1")
            manager.cleanOrphanSandboxes(tempRootDir.toString(), activeJobIds)

            assertTrue(SystemFileSystem.exists(activeJobSandbox), "Active job sandbox should not be deleted")
            assertFalse(SystemFileSystem.exists(orphanJobSandbox), "Orphan job sandbox/ should be deleted")
            assertTrue(SystemFileSystem.exists(metadataFile), "Non-sandbox metadata in orphan job directory must be preserved")
        } finally {
            if (SystemFileSystem.exists(tempRootDir)) {
                deleteRecursively(tempRootDir)
            }
        }
    }

    @Test
    fun testRegisterFailedDeletionRetriesSuccessfully() = runTest {
        val manager = SandboxCleanupManager()
        val tempRootDir = Path("build/test_failed_del_${Random.nextInt(100000)}")
        val dummyPath = Path(tempRootDir, "sandbox_locked")

        try {
            SystemFileSystem.createDirectories(dummyPath)
            assertTrue(SystemFileSystem.exists(dummyPath))

            manager.registerFailedDeletion(dummyPath.toString())
            manager.cleanOrphanSandboxes(tempRootDir.toString(), emptySet())

            assertFalse(SystemFileSystem.exists(dummyPath), "Pending failed path should be deleted during cleanup sweep")
        } finally {
            if (SystemFileSystem.exists(tempRootDir)) {
                deleteRecursively(tempRootDir)
            }
        }
    }

    @Test
    fun testCleanOrphanSandboxesDoesNotTraverseSymlinkOrJunctionInsideSandbox() = runTest {
        val manager = SandboxCleanupManager()
        val tempRoot = Files.createTempDirectory("ptk_orphan_link_").toFile()
        val externalVictimDir = Files.createTempDirectory("ptk_external_victim_").toFile()

        try {
            val victimFile = File(externalVictimDir, "do_not_delete.txt").apply { writeText("precious") }
            val orphanSandboxDir = File(tempRoot, "jobs/job-orphan-link/sandbox").apply { mkdirs() }
            val nestedLink = File(orphanSandboxDir, "escape_link")
            val created = createTestDirLink(nestedLink, externalVictimDir)
            assertTrue(created, "Test must create a symlink or Windows directory junction")

            manager.cleanOrphanSandboxes(tempRoot.absolutePath, emptySet())

            assertFalse(Files.exists(orphanSandboxDir.toPath(), LinkOption.NOFOLLOW_LINKS), "Orphan sandbox must be deleted")
            assertTrue(externalVictimDir.exists(), "External target directory must NEVER be deleted via link")
            assertTrue(victimFile.exists(), "External target file must NEVER be deleted via link")
        } finally {
            deleteRecursively(Path(tempRoot.absolutePath))
            deleteRecursively(Path(externalVictimDir.absolutePath))
        }
    }
}
