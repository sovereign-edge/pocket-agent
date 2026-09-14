package dev.pocketagent.free

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

/** A downloadable model file. [sha256] is lowercase hex; when set, the file is rejected unless it matches. */
data class ModelFile(val url: String, val fileName: String, val sizeBytes: Long, val sha256: String?)

data class DownloadProgress(val downloadedBytes: Long, val totalBytes: Long)

/**
 * Downloads multi-gigabyte model files into app storage. Resumes interrupted downloads with HTTP Range requests,
 * verifies the SHA-256, and only then renames `<name>.part` to its final name, so a half-written or tampered file is
 * never loaded.
 */
class ModelDownloader(private val http: OkHttpClient, private val dir: File) {

    fun installedFile(model: ModelFile): File? = File(dir, model.fileName).takeIf { it.isFile && it.length() == model.sizeBytes }

    suspend fun download(model: ModelFile, onProgress: (DownloadProgress) -> Unit): File = withContext(Dispatchers.IO) {
        dir.mkdirs()
        installedFile(model)?.let { return@withContext it }

        val part = File(dir, model.fileName + ".part")
        val needed = model.sizeBytes - (if (part.exists()) part.length() else 0L)
        val free = dir.usableSpace
        if (needed > free - SAFETY_MARGIN_BYTES) {
            throw IOException("Not enough free space: need ${gb(needed)} GB more, ${gb(free)} GB available.")
        }

        var offset = if (part.exists()) part.length() else 0L
        if (offset > model.sizeBytes) {
            part.delete()
            offset = 0L
        }

        if (offset < model.sizeBytes) {
            val request = Request.Builder().url(model.url)
                .apply { if (offset > 0) header("Range", "bytes=$offset-") }
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Download failed: HTTP ${response.code}")
                // A server that ignores Range sends the whole file again (200 instead of 206); start over.
                if (offset > 0 && response.code != 206) offset = 0L
                val body = response.body ?: throw IOException("Empty response")
                RandomAccessFile(part, "rw").use { out ->
                    out.setLength(offset)
                    out.seek(offset)
                    val buffer = ByteArray(1 shl 16)
                    val input = body.byteStream()
                    var done = offset
                    var lastReport = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        if (done - lastReport >= REPORT_EVERY_BYTES) {
                            onProgress(DownloadProgress(done, model.sizeBytes))
                            lastReport = done
                        }
                    }
                    onProgress(DownloadProgress(done, model.sizeBytes))
                }
            }
        }

        if (part.length() != model.sizeBytes) {
            throw IOException("Download incomplete: ${part.length()} of ${model.sizeBytes} bytes. Try again to resume.")
        }
        model.sha256?.let { expected ->
            val actual = sha256(part)
            if (!actual.equals(expected, ignoreCase = true)) {
                part.delete()
                throw IOException("Checksum mismatch for ${model.fileName}; the file was deleted.")
            }
        }
        val target = File(dir, model.fileName)
        if (!part.renameTo(target)) throw IOException("Could not finalize ${model.fileName}.")
        target
    }

    fun delete(model: ModelFile) {
        File(dir, model.fileName).delete()
        File(dir, model.fileName + ".part").delete()
    }

    companion object {
        private const val SAFETY_MARGIN_BYTES = 512L * 1024 * 1024
        private const val REPORT_EVERY_BYTES = 4L * 1024 * 1024

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private fun gb(bytes: Long) = "%.1f".format(bytes / 1_073_741_824.0)
    }
}
