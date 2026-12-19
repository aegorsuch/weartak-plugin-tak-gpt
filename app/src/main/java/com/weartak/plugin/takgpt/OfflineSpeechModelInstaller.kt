package com.weartak.plugin.takgpt

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.zip.ZipInputStream

internal object OfflineSpeechModelInstaller {

    const val MODEL_DIRECTORY = "vosk-model-small-en-us-0.15"
    private const val MODEL_ARCHIVE = "$MODEL_DIRECTORY.zip"
    private const val REQUIRED_MODEL_FILE = "am/final.mdl"
    private const val MAX_UNPACKED_BYTES = 128L * 1024L * 1024L

    fun install(context: Context): File {
        val target = File(context.noBackupFilesDir, MODEL_DIRECTORY)
        if (File(target, REQUIRED_MODEL_FILE).isFile) return target
        return install(context.assets.open(MODEL_ARCHIVE), target)
    }

    internal fun install(archive: InputStream, target: File): File {
        val parent = target.parentFile ?: throw IOException("Model directory has no parent.")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("Could not create offline model storage.")
        }

        val staging = File(parent, "${target.name}.staging")
        deleteTree(staging)
        if (!staging.mkdirs()) throw IOException("Could not create offline model staging directory.")

        try {
            val stagingPrefix = staging.canonicalPath + File.separator
            var unpackedBytes = 0L
            ZipInputStream(archive).use { zip ->
                while (true) {
                    if (Thread.currentThread().isInterrupted) {
                        throw InterruptedIOException("Offline model extraction interrupted.")
                    }
                    val entry = zip.nextEntry ?: break
                    val rootPrefix = "$MODEL_DIRECTORY/"
                    if (entry.name != MODEL_DIRECTORY && !entry.name.startsWith(rootPrefix)) {
                        throw IOException("Unexpected path in offline model archive.")
                    }

                    val relativePath = if (entry.name == MODEL_DIRECTORY) {
                        ""
                    } else {
                        entry.name.removePrefix(rootPrefix)
                    }
                    if (relativePath.isNotEmpty()) {
                        val output = File(staging, relativePath).canonicalFile
                        if (!output.path.startsWith(stagingPrefix)) {
                            throw IOException("Unsafe path in offline model archive.")
                        }
                        if (entry.isDirectory) {
                            if (!output.isDirectory && !output.mkdirs()) {
                                throw IOException("Could not create offline model directory.")
                            }
                        } else {
                            val outputParent = output.parentFile
                                ?: throw IOException("Offline model file has no parent.")
                            if (!outputParent.isDirectory && !outputParent.mkdirs()) {
                                throw IOException("Could not create offline model directory.")
                            }
                            FileOutputStream(output).use { destination ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                while (true) {
                                    if (Thread.currentThread().isInterrupted) {
                                        throw InterruptedIOException("Offline model extraction interrupted.")
                                    }
                                    val count = zip.read(buffer)
                                    if (count < 0) break
                                    unpackedBytes += count
                                    if (unpackedBytes > MAX_UNPACKED_BYTES) {
                                        throw IOException("Offline model archive exceeds size limit.")
                                    }
                                    destination.write(buffer, 0, count)
                                }
                            }
                        }
                    }
                    zip.closeEntry()
                }
            }

            if (!File(staging, REQUIRED_MODEL_FILE).isFile) {
                throw IOException("Offline model archive is missing its acoustic model.")
            }
            deleteTree(target)
            if (!staging.renameTo(target)) {
                throw IOException("Could not install offline speech model.")
            }
            return target
        } catch (exception: IOException) {
            deleteTree(staging, exception)
            throw exception
        } catch (exception: SecurityException) {
            val installError = IOException("Could not safely install offline speech model.", exception)
            deleteTree(staging, installError)
            throw installError
        }
    }

    private fun deleteTree(path: File, originalError: IOException? = null) {
        if (path.exists() && !path.deleteRecursively()) {
            val cleanupError = IOException("Could not remove incomplete offline model data.")
            if (originalError != null) {
                originalError.addSuppressed(cleanupError)
            } else {
                throw cleanupError
            }
        }
    }
}
