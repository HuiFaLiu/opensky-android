package app.opensky.android.voice

import android.content.Context
import app.opensky.core.OnDeviceModelSpec
import app.opensky.core.OnDeviceModelStatus
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * Local-only verifier and atomic installer for optional on-device models stored at
 * `filesDir/models/<id>/<fileName>`.
 *
 * Guarantees zero network calls on startup and graceful fallback when models are absent.
 */
class OnDeviceModelManager(
    private val modelsRootDir: File
) {
    fun modelDir(spec: OnDeviceModelSpec): File = File(modelsRootDir, spec.id)

    fun modelFile(spec: OnDeviceModelSpec): File = File(modelDir(spec), spec.fileName)

    fun getStatus(
        spec: OnDeviceModelSpec,
        allowFallback: Boolean = false
    ): OnDeviceModelStatus {
        val file = modelFile(spec)
        if (!file.exists() || !file.isFile || file.length() <= 0L) {
            return if (allowFallback) OnDeviceModelStatus.FALLBACK else OnDeviceModelStatus.MISSING
        }
        val expected = spec.expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: return OnDeviceModelStatus.READY
        val actual = computeSha256Hex(file)
            ?: return if (allowFallback) OnDeviceModelStatus.FALLBACK else OnDeviceModelStatus.CORRUPT
        return if (actual == expected) {
            OnDeviceModelStatus.READY
        } else {
            if (allowFallback) OnDeviceModelStatus.FALLBACK else OnDeviceModelStatus.CORRUPT
        }
    }

    fun getReadyModelFile(spec: OnDeviceModelSpec): File? =
        if (getStatus(spec) == OnDeviceModelStatus.READY) modelFile(spec) else null

    fun catalogStatus(allowFallback: Boolean = true): Map<String, OnDeviceModelStatus> =
        OnDeviceModelSpec.ALL.associate { spec ->
            spec.id to getStatus(spec, allowFallback = allowFallback)
        }

    fun installAtomic(spec: OnDeviceModelSpec, input: InputStream): OnDeviceModelStatus {
        val dir = modelDir(spec)
        if (!dir.exists() && !dir.mkdirs()) {
            return OnDeviceModelStatus.MISSING
        }
        val target = modelFile(spec)
        val temp = File(dir, "${spec.fileName}.tmp")
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(IO_BUFFER_BYTES)
            temp.outputStream().use { out ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                }
                out.flush()
            }
            if (temp.length() <= 0L) {
                temp.delete()
                return OnDeviceModelStatus.CORRUPT
            }
            val expected = spec.expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (expected != null && digest.digest().toHexLower() != expected) {
                temp.delete()
                return OnDeviceModelStatus.CORRUPT
            }
            if (target.exists() && !target.delete()) {
                temp.delete()
                return OnDeviceModelStatus.CORRUPT
            }
            if (temp.renameTo(target)) {
                OnDeviceModelStatus.READY
            } else {
                temp.delete()
                OnDeviceModelStatus.CORRUPT
            }
        } catch (_: Throwable) {
            runCatching { temp.delete() }
            OnDeviceModelStatus.CORRUPT
        }
    }

    fun delete(spec: OnDeviceModelSpec): Boolean {
        val dir = modelDir(spec)
        val tempDeleted = File(dir, "${spec.fileName}.tmp").let { !it.exists() || it.delete() }
        val mainDeleted = modelFile(spec).let { !it.exists() || it.delete() }
        return tempDeleted && mainDeleted
    }

    private fun computeSha256Hex(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(IO_BUFFER_BYTES)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().toHexLower()
    }.getOrNull()

    private fun ByteArray.toHexLower(): String {
        val chars = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }

    companion object {
        private const val MODELS_DIR_NAME = "models"
        private const val IO_BUFFER_BYTES = 16 * 1024
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        fun fromContext(context: Context): OnDeviceModelManager =
            OnDeviceModelManager(File(context.applicationContext.filesDir, MODELS_DIR_NAME))
    }
}
