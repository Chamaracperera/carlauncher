package com.example.carlauncher.radio

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

/** Explicit, local-only export of installed radio PROGRAM files. Never reads /data/data,
 * user preferences, accounts, location, logcat, notification databases or unrelated APKs.
 * No root, shell, network upload, broad storage permission or FileProvider is needed.
 */
object RadioSupportExport {
    data class Result(val apkCount: Int, val libraryCount: Int, val bytes: Long)
    private const val MAX_FILE = 96L * 1024 * 1024
    private const val MAX_TOTAL = 240L * 1024 * 1024

    @Suppress("DEPRECATION")
    suspend fun save(context: Context, uri: Uri, selectedPackage: String?, report: String,
                     includeProgramFiles: Boolean): Result = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val packages = (listOfNotNull(selectedPackage) + XyRadioRules.knownPackages).distinct()
        val log = StringBuilder()
        val details = StringBuilder()
        val sums = StringBuilder()
        var bytes = 0L
        var apkCount = 0
        var libraryCount = 0
        val copied = mutableSetOf<String>()
        val buffer = ByteArray(32 * 1024)
        fun safe(value: String) = value.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val stream = app.contentResolver.openOutputStream(uri, "w")
            ?: throw IOException("The selected location did not provide a writable file")
        ZipOutputStream(stream.buffered()).use { zip ->
            // APKs are already compressed. Avoid CPU-heavy re-compression on a 2 GB player.
            zip.setLevel(Deflater.NO_COMPRESSION)
            fun text(name: String, value: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(value.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            suspend fun program(path: String?, entry: String): Boolean {
                coroutineContext.ensureActive()
                if (path.isNullOrBlank()) return false
                val file = File(path)
                val identity = file.canonicalPath
                if (identity in copied) return false
                if (!file.isFile || !file.canRead()) {
                    log.appendLine("UNREADABLE: $path (permissions are not bypassed)"); return false
                }
                val length = file.length()
                if (length <= 0 || length > MAX_FILE || bytes + length > MAX_TOTAL) {
                    log.appendLine("SKIPPED size limit: $path ($length bytes)"); return false
                }
                // Open BEFORE creating the ZIP entry so denied inputs do not look like exported APKs.
                val input = try { file.inputStream() } catch (e: IOException) {
                    log.appendLine("OPEN FAILED: $path (${e.javaClass.simpleName})"); return false
                } catch (e: SecurityException) {
                    log.appendLine("OPEN DENIED: $path"); return false
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var copiedBytes = 0L
                input.use {
                    zip.putNextEntry(ZipEntry(entry))
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = it.read(buffer)
                        if (n < 0) break
                        copiedBytes += n
                        check(copiedBytes <= MAX_FILE && bytes + copiedBytes <= MAX_TOTAL) {
                            "Program file grew beyond the export size limit"
                        }
                        zip.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                    }
                    zip.closeEntry()
                }
                bytes += copiedBytes
                copied += identity
                sums.appendLine(digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) } + "  " + entry)
                log.appendLine("EXPORTED: $entry ($copiedBytes bytes)")
                return true
            }
            text("RADIO_REPORT.txt", report)
            text("READ_ME.txt", """
                This archive was explicitly saved on the head unit by its user.
                It is for inspecting the installed factory radio's control/feedback interface.
                It is not an installable radio replacement. Do NOT install its extracted APKs.
                No private app-data directories, accounts, location or system logs were exported.
                Program files are included only if the OS allows reading them.
                Check EXPORT_LOG.txt for missing, inaccessible or skipped files.
                Save/share privately; no automatic network upload is performed.
            """.trimIndent())
            for (pkg in packages) {
                coroutineContext.ensureActive()
                val info = try {
                    app.packageManager.getPackageInfo(pkg, PackageManager.GET_SERVICES or
                        PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS or
                        PackageManager.GET_SHARED_LIBRARY_FILES)
                } catch (e: PackageManager.NameNotFoundException) {
                    log.appendLine("NOT INSTALLED OR NOT VISIBLE: $pkg"); continue
                } catch (e: SecurityException) {
                    log.appendLine("PACKAGE ACCESS DENIED: $pkg"); continue
                }
                details.appendLine("\nPACKAGE=$pkg; version=${info.versionName}; code=${info.versionCode}")
                info.services.orEmpty().forEach {
                    details.appendLine("service=${it.name}; exported=${it.exported}; permission=${it.permission}")
                }
                info.receivers.orEmpty().forEach {
                    details.appendLine("receiver=${it.name}; exported=${it.exported}; permission=${it.permission}")
                }
                info.providers.orEmpty().forEach {
                    details.appendLine("provider=${it.name}; authority=${it.authority}; exported=${it.exported}; read=${it.readPermission}; write=${it.writePermission}")
                }
                val ai = info.applicationInfo ?: continue
                details.appendLine("sourceDir=${ai.sourceDir}; publicSourceDir=${ai.publicSourceDir}")
                details.appendLine("sharedLibraryFiles=${ai.sharedLibraryFiles.orEmpty().joinToString()}")
                details.appendLine("nativeLibraryDir=${ai.nativeLibraryDir}")
                if (!includeProgramFiles) continue
                val folder = "programs/${safe(pkg)}"
                val base = if (program(ai.sourceDir, "$folder/base.apk")) true
                    else if (ai.publicSourceDir != ai.sourceDir)
                        program(ai.publicSourceDir, "$folder/public-resources.apk") else false
                if (base) apkCount++
                ai.splitSourceDirs.orEmpty().forEachIndexed { index, path ->
                    if (program(path, "$folder/split-$index.apk")) apkCount++
                }
                // Only libraries declared by this radio; no recursive filesystem search.
                ai.sharedLibraryFiles.orEmpty().take(16).forEachIndexed { index, path ->
                    if (program(path, "$folder/shared/$index-${safe(File(path).name)}")) libraryCount++
                }
                // Qt stub applications may keep their tuner bridge outside the APK.
                // Restrict native-library copies to radio/tuner/gala names; list other names only.
                val libs = ai.nativeLibraryDir?.let { File(it).listFiles() }.orEmpty()
                    .filter { it.isFile && it.name.endsWith(".so") }.sortedBy { it.name }
                details.appendLine("Native library names: ${libs.take(100).joinToString { it.name }}")
                libs.filter {
                    val name = it.name.lowercase()
                    "radio" in name || "tuner" in name || "gala" in name
                }.take(16).forEach {
                    if (program(it.path, "$folder/native/${safe(it.name)}")) libraryCount++
                }
            }
            log.appendLine("SUMMARY: APKs=$apkCount; libraries=$libraryCount; bytes=$bytes")
            text("PACKAGE_DETAILS.txt", details.toString())
            text("SHA256SUMS.txt", sums.toString())
            text("EXPORT_LOG.txt", log.toString())
        }
        Result(apkCount, libraryCount, bytes)
    }
}
