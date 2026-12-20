package com.weartak.plugin.takgpt

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OfflineSpeechModelInstallerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun install_extractsBundledModelFiles() {
        val target = File(temporaryFolder.root, OfflineSpeechModelInstaller.MODEL_DIRECTORY)
        val archive = createArchive(
            "am/final.mdl" to "acoustic model",
            "conf/model.conf" to "model configuration",
        )

        OfflineSpeechModelInstaller.install(ByteArrayInputStream(archive), target)

        assertEquals("acoustic model", File(target, "am/final.mdl").readText())
        assertEquals("model configuration", File(target, "conf/model.conf").readText())
    }

    @Test
    fun bundledModelAsset_extractsRequiredAcousticModel() {
        val context: Context = RuntimeEnvironment.getApplication()
        val target = File(temporaryFolder.root, OfflineSpeechModelInstaller.MODEL_DIRECTORY)
        val archive = context.assets.open("vosk-model-small-en-us-0.15.zip")

        OfflineSpeechModelInstaller.install(archive, target)

        assertTrue(File(target, "am/final.mdl").length() > 0L)
    }

    @Test
    fun install_rejectsEntriesOutsideModelDirectory() {
        val parent = temporaryFolder.root
        val target = File(parent, OfflineSpeechModelInstaller.MODEL_DIRECTORY)
        val escapedFile = File(parent, "escaped.txt")
        val archive = createArchive(
            "am/final.mdl" to "acoustic model",
            "../../escaped.txt" to "outside",
        )

        try {
            OfflineSpeechModelInstaller.install(ByteArrayInputStream(archive), target)
            throw AssertionError("Expected unsafe archive path to fail.")
        } catch (_: IOException) {
            assertFalse(escapedFile.exists())
            assertTrue(target.exists().not())
        }
    }

    private fun createArchive(vararg files: Pair<String, String>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("${OfflineSpeechModelInstaller.MODEL_DIRECTORY}/"))
            zip.closeEntry()
            files.forEach { (name, contents) ->
                zip.putNextEntry(ZipEntry("${OfflineSpeechModelInstaller.MODEL_DIRECTORY}/$name"))
                zip.write(contents.toByteArray())
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }
}
