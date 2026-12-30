package io.nekohasekai.sfa.vendor

import io.nekohasekai.sfa.BuildConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The current track uses four-component names (1.14.4.1); semver.IsValid rejects them, so a
 * semver-only comparison silently skipped every release. versionCode must decide first.
 */
class GitHubUpdateCheckerVersionTest {
    private val checker = GitHubUpdateChecker()

    @Test
    fun `newer versionCode is offered even when versionName is not semver`() {
        val metadata = GitHubUpdateChecker.VersionMetadata(
            versionCode = BuildConfig.VERSION_CODE + 1,
            versionName = "1.14.4.2",
        )
        assertTrue(checker.isNewerThanCurrent(metadata))
    }

    @Test
    fun `same versionCode is not offered`() {
        val metadata = GitHubUpdateChecker.VersionMetadata(
            versionCode = BuildConfig.VERSION_CODE,
            versionName = "1.14.4.1",
        )
        assertFalse(checker.isNewerThanCurrent(metadata))
    }

    @Test
    fun `older versionCode is not offered`() {
        val metadata = GitHubUpdateChecker.VersionMetadata(
            versionCode = BuildConfig.VERSION_CODE - 1,
            versionName = "1.14.4.0",
        )
        assertFalse(checker.isNewerThanCurrent(metadata))
    }
}
