package com.weartak.plugin.takgpt

import android.content.Context
import android.content.ContextWrapper
import android.util.AtomicFile
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [VoiceDiagnosticLogTest.AtomicFileRenameShadow::class])
class VoiceDiagnosticLogTest {
    // Android's Linux rename replaces the destination; Windows File.renameTo does not.
    @Implements(AtomicFile::class, callThroughByDefault = true)
    class AtomicFileRenameShadow {
        companion object {
            var failRename = false

            @JvmStatic
            @Implementation
            fun rename(source: File, destination: File) {
                if (!failRename) {
                    Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    private val base: Context = RuntimeEnvironment.getApplication()
    private val directory = File(base.noBackupFilesDir, "voice-test-${UUID.randomUUID()}")
    private val context = object : ContextWrapper(base) {
        override fun getNoBackupFilesDir(): File = directory
    }

    init {
        check(directory.mkdirs())
    }

    @After
    fun cleanUp() {
        check(directory.deleteRecursively())
    }

    @Test
    fun defaultOffAndStateSurvivesRecreation() {
        val log = VoiceDiagnosticLog(context)
        assertFalse(log.isEnabled())
        assertNull(log.record("private"))
        assertTrue(log.readEntries().isEmpty())
        assertTrue(directory.listFiles()!!.isEmpty())

        log.setEnabled(true)
        val before = System.currentTimeMillis()
        val id = log.record("go north")
        val after = System.currentTimeMillis()
        assertNotNull(id)
        val recreated = VoiceDiagnosticLog(context)
        assertTrue(recreated.isEnabled())
        val entry = recreated.readEntries().single()
        assertEquals(id, entry.id)
        assertEquals("go north", entry.text)
        assertEquals("pending", entry.outcome)
        assertTrue(entry.timestamp in before..after)
        recreated.updateOutcome(id!!, "unrecognized")
        recreated.setEnabled(false)

        val third = VoiceDiagnosticLog(context)
        assertFalse(third.isEnabled())
        assertNull(third.record("not saved"))
        assertEquals("unrecognized", third.readEntries().single().outcome)
        assertTrue(File(directory, "voice-diagnostic-log.json").isFile)
    }

    @Test
    fun capsHistoryAndTextAndIgnoresEvictedIds() {
        val log = VoiceDiagnosticLog(context)
        log.setEnabled(true)
        val first = log.record("first")!!
        repeat(99) { log.record("entry $it") }
        val last = log.record("x".repeat(1999) + "\uD83D\uDE00" + "end")!!

        log.updateOutcome(first, "ignored")
        val entries = VoiceDiagnosticLog(context).readEntries()
        assertEquals(100, entries.size)
        assertEquals("entry 0", entries.first().text)
        assertEquals(last, entries.last().id)
        assertEquals("x".repeat(1999), entries.last().text)
    }

    @Test
    fun clearPersistsWithoutChangingEnabledState() {
        val log = VoiceDiagnosticLog(context)
        log.setEnabled(true)
        val id = log.record("secret")!!
        log.clear()
        log.updateOutcome(id, "ignored")
        val recreated = VoiceDiagnosticLog(context)
        assertTrue(recreated.isEnabled())
        assertTrue(recreated.readEntries().isEmpty())
        assertFalse(File(directory, "voice-diagnostic-log.json").readText().contains("secret"))
        recreated.setEnabled(false)
        recreated.clear()
        assertFalse(VoiceDiagnosticLog(context).isEnabled())
    }

    @Test
    fun concurrentInstancesDoNotLoseEntries() {
        val instances = List(4) { VoiceDiagnosticLog(context) }
        instances.first().setEnabled(true)
        val executor = Executors.newFixedThreadPool(instances.size)
        try {
            val tasks = (0 until 80).map { index ->
                executor.submit<String> { instances[index % instances.size].record("command $index")!! }
            }
            val ids = tasks.map { it.get(30, TimeUnit.SECONDS) }
            val entries = VoiceDiagnosticLog(context).readEntries()
            assertEquals(80, entries.size)
            assertEquals(ids.toSet(), entries.map { it.id }.toSet())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun malformedDataAndWriteFailuresPropagate() {
        val file = File(directory, "voice-diagnostic-log.json")
        file.writeText("not json")
        val log = VoiceDiagnosticLog(context)
        try {
            log.isEnabled()
            throw AssertionError("Expected malformed data to fail")
        } catch (_: org.json.JSONException) {
        }
        check(file.delete())
        check(file.mkdir())
        try {
            log.setEnabled(true)
            throw AssertionError("Expected storage failure")
        } catch (_: java.io.IOException) {
        }
    }

    @Test
    fun atomicFileRecoversBackup() {
        val log = VoiceDiagnosticLog(context)
        log.setEnabled(true)
        val id = log.record("recover me")
        val file = File(directory, "voice-diagnostic-log.json")
        check(file.renameTo(File("${file.path}.bak")))
        file.writeText("interrupted write")
        assertEquals(id, VoiceDiagnosticLog(context).readEntries().single().id)
    }

    @Test
    fun silentAtomicRenameFailureIsReported() {
        val log = VoiceDiagnosticLog(context)
        log.setEnabled(true)
        AtomicFileRenameShadow.failRename = true
        try {
            log.record("not committed")
            throw AssertionError("Expected failed commit")
        } catch (_: java.io.IOException) {
        } finally {
            AtomicFileRenameShadow.failRename = false
        }
        assertTrue(log.readEntries().isEmpty())
    }
}
