package app.opensky.android.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports recent redacted task trajectories, anomaly summaries, and device environment metadata
 * into a self-contained `.zip` archive ready for Android Share Sheet or SAF Save-to-File.
 */
object TaskTraceExporter {
    private const val MAX_EXPORT_SESSIONS = 15

    fun suggestedFileName(nowMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMs))
        return "sora-trace-$stamp.zip"
    }

    fun exportToCacheZip(context: Context): File {
        TaskTraceRecorder.init(context)
        val exportsDir = File(context.cacheDir, "exports").apply { mkdirs() }
        // Keep cache tidy (retain at most 5 previous export zips)
        exportsDir.listFiles { f -> f.isFile && f.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(4)
            ?.forEach { runCatching { it.delete() } }

        val outFile = File(exportsDir, suggestedFileName())
        FileOutputStream(outFile).use { fos ->
            writeZipToStream(context, fos)
        }
        return outFile
    }

    fun writeZipToUri(context: Context, uri: Uri): Boolean {
        TaskTraceRecorder.init(context)
        return runCatching {
            context.contentResolver.openOutputStream(uri)?.use { os ->
                writeZipToStream(context, os)
            } ?: return false
            true
        }.getOrDefault(false)
    }

    fun buildShareIntent(context: Context, zipFile: File): Intent {
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, zipFile)
        return Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Sora 任务轨迹诊断包 (${zipFile.name})")
            putExtra(Intent.EXTRA_TEXT, "包含最近任务的执行轨迹、异常循环/卡死记录与脱敏环境信息。")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun writeZipToStream(context: Context, outputStream: OutputStream) {
        val sessions = TaskTraceRecorder.currentStore()
            ?.loadRecentSessions(limit = MAX_EXPORT_SESSIONS)
            .orEmpty()
        val envJson = buildEnvJson(context)
        val summaryMd = buildBundleMarkdown(envJson, sessions)

        ZipOutputStream(BufferedOutputStream(outputStream)).use { zos ->
            putUtf8Entry(zos, "README_SUMMARY.md", summaryMd)
            putUtf8Entry(zos, "device_env.json", envJson.toString(2))
            sessions.forEachIndexed { idx, s ->
                val idxPrefix = String.format(Locale.US, "%02d", idx + 1)
                val safeId = s.sessionId.replace(Regex("[^A-Za-z0-9_\\-]"), "_")
                putUtf8Entry(zos, "sessions/${idxPrefix}_$safeId.json", s.toJson().toString(2))
            }
        }
    }

    private fun putUtf8Entry(zos: ZipOutputStream, name: String, content: String) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private fun buildEnvJson(context: Context): JSONObject {
        val pm = context.packageManager
        val pkgInfo = runCatching { pm.getPackageInfo(context.packageName, 0) }.getOrNull()
        val versionName = pkgInfo?.versionName ?: "unknown"
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo?.longVersionCode ?: 0L
        } else {
            @Suppress("DEPRECATION")
            (pkgInfo?.versionCode ?: 0).toLong()
        }
        val dm = context.resources.displayMetrics
        val snap = AgentTelemetryBus.snapshot.value
        return JSONObject().apply {
            put("appPackage", context.packageName)
            put("appVersionName", versionName)
            put("appVersionCode", versionCode)
            put("androidSdk", Build.VERSION.SDK_INT)
            put("androidRelease", Build.VERSION.RELEASE ?: "")
            put("manufacturer", Build.MANUFACTURER ?: "")
            put("model", Build.MODEL ?: "")
            put("screenWidthPx", dm.widthPixels)
            put("screenHeightPx", dm.heightPixels)
            put("density", dm.density.toDouble())
            put("activeBackend", snap.activeBackend)
            put("captureChannel", snap.captureChannel)
            put("vlmP50Ms", snap.vlmP50Ms ?: JSONObject.NULL)
            put("vlmP95Ms", snap.vlmP95Ms ?: JSONObject.NULL)
            put("batchRatioPercent", snap.batchRatioPercent)
            put("cacheHitRatePercent", snap.cacheHitRatePercent)
            put("exportedAtMs", System.currentTimeMillis())
        }
    }

    private fun buildBundleMarkdown(env: JSONObject, sessions: List<TaskTraceSession>): String {
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        return buildString {
            append("# Sora Task Trajectory & Diagnostic Report\n\n")
            append("- **App**: `").append(env.optString("appVersionName"))
                .append("` (code ").append(env.optLong("appVersionCode")).append(")\n")
            append("- **Device**: ").append(env.optString("manufacturer")).append(" ")
                .append(env.optString("model")).append(" · Android ")
                .append(env.optString("androidRelease")).append(" (API ").append(env.optInt("androidSdk")).append(")\n")
            append("- **Screen**: ").append(env.optInt("screenWidthPx")).append("x")
                .append(env.optInt("screenHeightPx")).append(" (density=")
                .append(String.format(Locale.US, "%.2f", env.optDouble("density"))).append(")\n")
            append("- **Exported**: ").append(df.format(Date(env.optLong("exportedAtMs")))).append("\n")
            append("- **Included Sessions**: ").append(sessions.size).append("\n\n")

            if (sessions.isEmpty()) {
                append("_No recorded task sessions yet._\n")
                return@buildString
            }

            append("## Sessions Overview\n")
            append("| # | Time | Outcome | Turns | Anomalies | Goal |\n")
            append("|---|---|---|---:|---:|---|\n")
            sessions.forEachIndexed { idx, s ->
                append("| ").append(idx + 1)
                    .append(" | ").append(df.format(Date(s.startedAtMs)))
                    .append(" | `").append(s.outcome).append("`")
                    .append(" | ").append(s.turns.size)
                    .append(" | ").append(s.anomalies.size)
                    .append(" | ").append(s.goal.replace("|", "/").take(60))
                    .append(" |\n")
            }
            append("\n")

            // Detailed breakdown of the latest 5 sessions (or any session with anomalies)
            val detailed = sessions.filterIndexed { idx, s -> idx < 5 || s.anomalies.isNotEmpty() }.take(8)
            detailed.forEach { s ->
                append(TaskTraceRecorder.formatSessionMarkdown(s)).append("\n")
            }
        }
    }
}
