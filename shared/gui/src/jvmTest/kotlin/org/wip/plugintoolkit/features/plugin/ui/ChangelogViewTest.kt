package org.wip.plugintoolkit.features.plugin.ui

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.jetbrains.compose.resources.stringResource
import org.junit.Rule
import org.wip.plugintoolkit.api.Release
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.changelog_filter_major
import plugintoolkit.composeapp.generated.resources.changelog_filter_minor
import plugintoolkit.composeapp.generated.resources.changelog_filter_patch
import plugintoolkit.composeapp.generated.resources.changelog_filter_reset
import plugintoolkit.composeapp.generated.resources.changelog_version_title
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChangelogViewTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private val sampleReleases = listOf(
        Release(version = "2.1.0", date = "2026-12-01", categories = mapOf("Added" to listOf("New v2.1 engine"))),
        Release(version = "2.0.1", date = "2026-11-20", categories = mapOf("Fixed" to listOf("Hotfix v2.0.1"))),
        Release(version = "1.8.2", date = "2026-11-13", categories = mapOf("Fixed" to listOf("Dictionary fix"))),
        Release(version = "1.8.1", date = "2026-11-10", categories = mapOf("Fixed" to listOf("Minor patch"))),
        Release(version = "1.7.0", date = "2026-10-01", categories = mapOf("Added" to listOf("Feature 1.7")))
    )

    @Test
    fun parseSemverPartsHandlesStandardAndPrefixedVersions() {
        assertEquals(SemverParts("1", "8", "2"), parseSemverParts("1.8.2"))
        assertEquals(SemverParts("1", "8", "2-beta.1"), parseSemverParts("v1.8.2-beta.1"))
        assertEquals(SemverParts("2", "0", null), parseSemverParts("2.0"))
        assertEquals(SemverParts("3", null, null), parseSemverParts("v3"))
    }

    @Test
    fun filterReleasesCascadesMajorMinorPatchAndResetsCleanly() {
        var filter = ChangelogVersionFilterState()
        assertFalse(filter.hasActiveFilter)
        assertEquals(5, filterReleasesByVersion(sampleReleases, filter).size)

        filter = filter.selectMajor("1")
        assertTrue(filter.hasActiveFilter)
        assertEquals(listOf("1.8.2", "1.8.1", "1.7.0"), filterReleasesByVersion(sampleReleases, filter).map { it.version })

        filter = filter.selectMinor("1", "8")
        assertEquals(listOf("1.8.2", "1.8.1"), filterReleasesByVersion(sampleReleases, filter).map { it.version })

        filter = filter.selectPatch(SemverParts("1", "8", "2"))
        assertEquals(listOf("1.8.2"), filterReleasesByVersion(sampleReleases, filter).map { it.version })

        // Clearing patch preserves major + minor
        filter = filter.clearPatch()
        assertEquals(listOf("1.8.2", "1.8.1"), filterReleasesByVersion(sampleReleases, filter).map { it.version })

        // Switching major resets minor and patch
        filter = filter.selectMajor("2")
        assertEquals(listOf("2.1.0", "2.0.1"), filterReleasesByVersion(sampleReleases, filter).map { it.version })
        assertEquals(null, filter.selectedMinor)
        assertEquals(null, filter.selectedPatch)
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Test
    fun changelogContentRendersThreeDropdownsAndFiltersReleases() {
        var majorLabel = ""
        var minorLabel = ""
        var patchLabel = ""
        var resetLabel = ""
        var latestVersionTitle = ""

        composeTestRule.setContent {
            majorLabel = stringResource(Res.string.changelog_filter_major)
            minorLabel = stringResource(Res.string.changelog_filter_minor)
            patchLabel = stringResource(Res.string.changelog_filter_patch)
            resetLabel = stringResource(Res.string.changelog_filter_reset)
            latestVersionTitle = stringResource(Res.string.changelog_version_title, "2.1.0")
            MaterialExpressiveTheme {
                ChangelogContent(
                    versions = sampleReleases,
                    showLevelFilter = true
                )
            }
        }

        // All three fixed-width dropdown labels are visible
        composeTestRule.onNodeWithText(majorLabel).assertIsDisplayed()
        composeTestRule.onNodeWithText(minorLabel).assertIsDisplayed()
        composeTestRule.onNodeWithText(patchLabel).assertIsDisplayed()

        // Open Major dropdown and pick v1
        composeTestRule.onNodeWithText(majorLabel).performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("v1").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()

        // Open Minor dropdown (now scoped to v1) and pick v1.8
        composeTestRule.onNodeWithText(minorLabel).performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("v1.8").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()

        // Open Patch dropdown (now scoped to v1.8) and pick v1.8.2
        composeTestRule.onNodeWithText(patchLabel).performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onAllNodesWithText("v1.8.2").onFirst().assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()

        // Reset button appears and restores all versions
        composeTestRule.onNodeWithText(resetLabel).assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(latestVersionTitle).assertIsDisplayed()
    }
}
