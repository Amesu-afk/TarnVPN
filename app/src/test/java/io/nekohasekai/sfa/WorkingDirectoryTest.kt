package io.nekohasekai.sfa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkingDirectoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `legacy external working files move into the internal directory`() {
        val legacy = temporaryFolder.newFolder("legacy")
        val reportDir = File(legacy, "crash_reports/report-1").apply { mkdirs() }
        File(reportDir, "go.log").writeText("log")
        File(legacy, "CrashReport-JVM.log").writeText("pending")
        File(legacy, "cfg.json").writeText("{}")

        val target = File(temporaryFolder.root, "internal/work")
        WorkingDirectory.migrateLegacyDirectory(legacy, target)

        assertEquals("log", File(target, "crash_reports/report-1/go.log").readText())
        assertEquals("pending", File(target, "CrashReport-JVM.log").readText())
        assertEquals("{}", File(target, "cfg.json").readText())
        assertFalse("legacy directory must not keep a readable copy", legacy.exists())
    }

    @Test
    fun `existing internal files are not overwritten by legacy copies`() {
        val legacy = temporaryFolder.newFolder("legacy")
        File(legacy, "same.txt").writeText("legacy")
        val target = temporaryFolder.newFolder("target")
        File(target, "same.txt").writeText("current")

        WorkingDirectory.migrateLegacyDirectory(legacy, target)

        assertEquals("current", File(target, "same.txt").readText())
        assertFalse(File(legacy, "same.txt").exists())
    }

    @Test
    fun `missing legacy directory is a no-op`() {
        val target = File(temporaryFolder.root, "internal/work")
        WorkingDirectory.migrateLegacyDirectory(File(temporaryFolder.root, "absent"), target)
        assertFalse(target.exists())
    }
}
