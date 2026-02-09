package com.simplexray.an.common

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.io.IOException
import android.os.Build
import android.system.Os
import android.system.ErrnoException
import java.security.MessageDigest

object FileUtils {
    private const val TAG = "FileUtils"

    data class GeoFiles(val geoip: File, val geosite: File)

    fun ensureGeoFiles(context: Context): GeoFiles {
        val filesDir = context.filesDir
        val geoip = File(filesDir, "geoip.dat")
        val geosite = File(filesDir, "geosite.dat")
        copyAssetIfMissing(context, "geoip.dat", geoip)
        copyAssetIfMissing(context, "geosite.dat", geosite)
        return GeoFiles(geoip, geosite)
    }

    fun copyAssetIfMissing(context: Context, assetName: String, targetFile: File) {
        if (targetFile.exists()) {
            return
        }
        targetFile.parentFile?.mkdirs()
        try {
            context.assets.open(assetName).use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var read = input.read(buffer)
                    while (read >= 0) {
                        output.write(buffer, 0, read)
                        read = input.read(buffer)
                    }
                }
            }
            Log.d(TAG, "Copied asset $assetName to ${targetFile.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy asset $assetName", e)
        }
    }

    fun copyAssetAndChmodExecutable(context: Context, assetPath: String, targetFile: File): Boolean {
        targetFile.parentFile?.mkdirs()
        try {
            context.assets.open(assetPath).use { input ->
                FileOutputStream(targetFile, false).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var read = input.read(buffer)
                    while (read >= 0) {
                        output.write(buffer, 0, read)
                        read = input.read(buffer)
                    }
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Failed to copy asset $assetPath to ${targetFile.absolutePath}", e)
            return false
        }

        return chmod0700(targetFile.absolutePath)
    }

    fun statUidGid(file: File): Pair<Int, Int> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                val stat = Os.stat(file.absolutePath)
                Pair(stat.st_uid, stat.st_gid)
            } else {
                Pair(-1, -1)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stat file: ${file.absolutePath}", e)
            Pair(-1, -1)
        }
    }

    fun chmod0700(path: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                try {
                    Os.chmod(path, 0x1C0) // 0700
                } catch (e: ErrnoException) {
                    Log.e(TAG, "chmod failed via Os.chmod", e)
                    File(path).setExecutable(true, true)
                }
            } else {
                File(path).setExecutable(true, true)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to chmod executable: $path", e)
            false
        }
    }

    fun permissionsString(file: File): String {
        val canRead = if (file.canRead()) "r" else "-"
        val canWrite = if (file.canWrite()) "w" else "-"
        val canExec = if (file.canExecute()) "x" else "-"
        return "$canRead$canWrite$canExec"
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var read = input.read(buffer)
            while (read > 0) {
                digest.update(buffer, 0, read)
                read = input.read(buffer)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun tailLines(file: File, maxLines: Int): List<String> {
        if (!file.exists() || maxLines <= 0) {
            return emptyList()
        }
        val lines = ArrayList<String>(maxLines)
        RandomAccessFile(file, "r").use { raf ->
            var pointer = raf.length() - 1
            val sb = StringBuilder()
            while (pointer >= 0 && lines.size < maxLines) {
                raf.seek(pointer)
                val b = raf.readByte().toInt()
                if (b == '\n'.code) {
                    if (sb.isNotEmpty()) {
                        lines.add(sb.reverse().toString())
                        sb.setLength(0)
                    }
                } else if (b != '\r'.code) {
                    sb.append(b.toChar())
                }
                pointer--
            }
            if (sb.isNotEmpty() && lines.size < maxLines) {
                lines.add(sb.reverse().toString())
            }
        }
        lines.reverse()
        return lines
    }
}
