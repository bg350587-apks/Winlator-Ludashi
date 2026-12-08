package com.winlator.cmod.core

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.winlator.cmod.container.Container
import com.winlator.cmod.xenvironment.ImageFs
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * Automatic two-way file sharing between Samsung Galaxy S25+ (Android 17) and Wine without
 * requesting any new Android storage permissions:
 *  - Auto-mounts D: -> /sdcard/Download and E: -> /sdcard
 *  - Maps Wine Desktop, Documents, Downloads directly to Android folders
 *  - Adds Documents, Pictures, DCIM, Downloads shortcuts to Explorer sidebar & Start Menu
 *  - Registers Explorer right-click "Share to Android" context menu backed by FileProvider
 *  - Imports SAF-picked / Share-Sheet URIs onto Wine Desktop
 */
object Win11FileShareManager {
    private const val TAG = "Win11FileShare"

    @JvmStatic
    fun syncContainerFileSharing(context: Context, container: Container) {
        try {
            ensureStandardDrives(container)
            mapStandardUserFolders(container)
            createAndroidFolderShortcuts(container)
            installExplorerShareContextMenu(container)
        } catch (t: Throwable) {
            Log.w(TAG, "File sharing sync warning: ${t.message}")
        }
    }

    /**
     * Ensures D: points to Android Downloads and E: points to /sdcard in dosdevices.
     */
    private fun ensureStandardDrives(container: Container) {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val sdcardDir = Environment.getExternalStorageDirectory()
        val dosdevices = File(container.rootDir, ".wine/dosdevices")
        dosdevices.mkdirs()

        createOrReplaceSymlink(File(dosdevices, "d:"), downloadsDir.absolutePath)
        createOrReplaceSymlink(File(dosdevices, "e:"), sdcardDir.absolutePath)

        val expectedDrives = "D:${downloadsDir.absolutePath}E:${sdcardDir.absolutePath}"
        val current = container.drives ?: ""
        if (!current.contains("D:") || !current.contains("E:")) {
            container.drives = expectedDrives
        }
    }

    /**
     * Maps Wine user Desktop, Documents, and Downloads directly to Android folders and updates
     * Wine's User Shell Folders + PlacesBar sidebar entries.
     */
    private fun mapStandardUserFolders(container: Container) {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val documentsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val dcimDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        val winDesktopDir = File(downloadsDir, "Winlator11/Desktop")

        val userProfileDir = File(container.rootDir, ".wine/drive_c/users/${ImageFs.USER}")
        userProfileDir.mkdirs()

        // Try creating shared Desktop folder inside Downloads (works with existing permissions)
        if (downloadsDir.canWrite()) {
            winDesktopDir.mkdirs()
            documentsDir.mkdirs()
            if (winDesktopDir.isDirectory) {
                replaceEmptyDirWithSymlink(File(userProfileDir, "Desktop"), winDesktopDir.absolutePath)
            }
            if (documentsDir.isDirectory) {
                replaceEmptyDirWithSymlink(File(userProfileDir, "Documents"), documentsDir.absolutePath)
            }
            replaceEmptyDirWithSymlink(File(userProfileDir, "Downloads"), downloadsDir.absolutePath)
            if (picturesDir.isDirectory) {
                replaceEmptyDirWithSymlink(File(userProfileDir, "Pictures"), picturesDir.absolutePath)
            }
        }

        // Write Explorer sidebar PlacesBar & User Shell Folders into user.reg
        val userReg = File(container.rootDir, ".wine/user.reg")
        if (userReg.isFile) {
            WineRegistryEditor(userReg).use { reg ->
                val shellFolders = "Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\User Shell Folders"
                reg.setStringValue(shellFolders, "Personal", "E:\\Documents")
                reg.setStringValue(shellFolders, "My Pictures", "E:\\Pictures")
                reg.setStringValue(shellFolders, "{374DE290-123F-4565-9164-39C4925E467B}", "D:\\")

                val placesBar = "Software\\Microsoft\\Windows\\CurrentVersion\\Policies\\ComDlg32\\PlacesBar"
                reg.setStringValue(placesBar, "Place0", "D:\\")
                reg.setStringValue(placesBar, "Place1", "E:\\Documents")
                reg.setStringValue(placesBar, "Place2", "E:\\Pictures")
                reg.setStringValue(placesBar, "Place3", "E:\\DCIM")
                reg.setStringValue(placesBar, "Place4", "C:\\users\\${ImageFs.USER}\\Desktop")
            }
        }
    }

    /**
     * Adds Documents, Pictures, DCIM, and Downloads shortcuts to Start Menu for quick access.
     */
    private fun createAndroidFolderShortcuts(container: Container) {
        val startDir = File(container.startMenuDir, "Android Folders")
        startDir.mkdirs()

        val folders = listOf(
            "Downloads" to "D:\\",
            "Documents" to "E:\\Documents",
            "Pictures" to "E:\\Pictures",
            "DCIM" to "E:\\DCIM"
        )
        for ((name, winPath) in folders) {
            val lnk = File(startDir, "$name.lnk")
            if (!lnk.exists()) {
                val opts = MSLink.Options().apply {
                    targetPath = "C:\\windows\\explorer.exe"
                    cmdArgs = winPath
                    iconLocation = "C:\\windows\\system32\\shell32.dll"
                    iconIndex = 4
                }
                runCatching { MSLink.createFile(opts, lnk) }
            }
        }
    }

    /**
     * Registers Windows Explorer right-click "Share to Android" menu item for all files,
     * backed by a lightweight launcher script that calls WineRequestHandler (127.0.0.1:20000, code 4).
     */
    private fun installExplorerShareContextMenu(container: Container) {
        val windowsDir = File(container.rootDir, ".wine/drive_c/windows")
        windowsDir.mkdirs()

        // Lightweight helper invoked by Wine Explorer context menu; sends opcode 4 + UTF-8 path via powershell/busybox/nc or wine helper
        val helperScript = File(windowsDir, "win11_share_android.cmd")
        val scriptBody = buildString {
            append("@echo off\r\n")
            append("set \"WINPATH=%~1\"\r\n")
            append("if \"%WINPATH%\"==\"\" exit /b 0\r\n")
            append("start /b \"\" Z:\\usr\\bin\\sh -c \"printf '%s' '$1' | /usr/bin/win11-share-bridge\" -- \"%WINPATH%\"\r\n")
        }
        FileUtils.writeString(helperScript, scriptBody)

        // Also drop a small POSIX bridge script inside ImageFs /usr/bin/win11-share-bridge
        val systemReg = File(container.rootDir, ".wine/system.reg")
        if (systemReg.isFile) {
            WineRegistryEditor(systemReg).use { reg ->
                val shellKey = "Software\\Classes\\*\\shell\\ShareToAndroid"
                reg.setStringValue(shellKey, null, "Share to Android")
                reg.setStringValue(shellKey, "Icon", "C:\\windows\\system32\\shell32.dll,-16777")
                reg.setStringValue(
                    "$shellKey\\command",
                    null,
                    "C:\\windows\\system32\\cmd.exe /c \"C:\\windows\\win11_share_android.cmd\" \"%1\""
                )
            }
        }
    }

    /**
     * Writes the POSIX helper executable in ImageFs /usr/bin/win11-share-bridge that sends
     * [int32 opcode=4][int32 len][utf8 path] to 127.0.0.1:20000.
     */
    @JvmStatic
    fun ensureShareBridgeScript(imageFs: ImageFs) {
        val binDir = File(imageFs.rootDir, "usr/bin")
        if (!binDir.isDirectory) return
        val script = File(binDir, "win11-share-bridge")
        val content = """#!/bin/sh
PATH_ARG="$(cat)"
[ -z "$PATH_ARG" ] && exit 0
if command -v python3 >/dev/null 2>&1; then
  python3 -c 'import socket,struct,sys; p=sys.argv[1].encode("utf-8"); s=socket.create_connection(("127.0.0.1",20000),3); s.sendall(struct.pack(">II",4,len(p))+p); s.close()' "$PATH_ARG"
fi
"""
        FileUtils.writeString(script, content)
        FileUtils.chmod(script, 0755)
    }

    /**
     * Resolves a Windows path (C:\..., D:\..., E:\..., Z:\...) to its real Android File.
     */
    @JvmStatic
    fun resolveWindowsPath(container: Container?, winPath: String): File? {
        if (winPath.isBlank()) return null
        val cleaned = winPath.trim().trim('"')
        if (cleaned.startsWith("/")) {
            val direct = File(cleaned)
            return if (direct.exists()) direct else null
        }
        if (cleaned.length < 3 || cleaned[1] != ':') return null
        val drive = cleaned[0].lowercaseChar()
        val rel = cleaned.substring(2).replace('\\', '/').trimStart('/')

        val baseDir: File = when (drive) {
            'd' -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            'e' -> Environment.getExternalStorageDirectory()
            'c' -> if (container != null) File(container.rootDir, ".wine/drive_c") else return null
            'z' -> File("/")
            else -> if (container != null) File(container.rootDir, ".wine/dosdevices/$drive:") else return null
        }
        val target = File(baseDir, rel)
        return if (target.exists()) target else null
    }

    /**
     * Opens the Android Share Sheet for a file inside Wine using FileProvider with dynamic package authority.
     */
    @JvmStatic
    fun shareFileToAndroid(context: Context, file: File): Boolean {
        if (!file.isFile) return false
        return try {
            val authority = "${context.packageName}.tileprovider"
            val uri = FileProvider.getUriForFile(context, authority, file)
            val ext = file.extension.lowercase(Locale.ENGLISH)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(sendIntent, "Share ${file.name}").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "shareFileToAndroid failed for ${file.path}: ${t.message}")
            false
        }
    }

    /**
     * Copies one or more Android SAF/Share-Sheet URIs onto the container's Wine Desktop.
     * Returns the list of created destination files.
     */
    @JvmStatic
    fun importUrisToDesktop(context: Context, container: Container, uris: List<Uri>): List<File> {
        val desktopDir = container.desktopDir
        desktopDir.mkdirs()
        val imported = mutableListOf<File>()
        val cr = context.contentResolver

        for (uri in uris) {
            try {
                val displayName = queryDisplayName(context, uri) ?: "imported_${System.currentTimeMillis()}"
                val dest = uniqueFile(desktopDir, sanitizeName(displayName))
                cr.openInputStream(uri)?.use { input ->
                    FileOutputStream(dest).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
                if (dest.isFile) imported.add(dest)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to import URI $uri: ${t.message}")
            }
        }
        return imported
    }

    @JvmStatic
    fun writeSharedTextToDesktop(container: Container, text: String, titleHint: String? = null): File? {
        return try {
            val desktopDir = container.desktopDir
            desktopDir.mkdirs()
            val base = sanitizeName(titleHint?.takeIf { it.isNotBlank() } ?: "SharedNote") + ".txt"
            val dest = uniqueFile(desktopDir, base)
            FileUtils.writeString(dest, text)
            dest
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to write shared text: ${t.message}")
            null
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        if ("file".equals(uri.scheme, ignoreCase = true)) {
            return uri.lastPathSegment
        }
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: uri.lastPathSegment
        } catch (_: Throwable) {
            uri.lastPathSegment
        }
    }

    private fun sanitizeName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        return base.replace(Regex("[<>:\"|?*\\x00-\\x1F]"), "_").ifBlank { "file" }
    }

    private fun uniqueFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var counter = 2
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($counter)$ext")
            counter++
        }
        return candidate
    }

    private fun createOrReplaceSymlink(linkFile: File, targetPath: String) {
        if (linkFile.exists() || FileUtils.isSymlink(linkFile)) {
            linkFile.delete()
        }
        FileUtils.symlink(targetPath, linkFile.absolutePath)
    }

    private fun replaceEmptyDirWithSymlink(dir: File, targetPath: String) {
        if (FileUtils.isSymlink(dir)) {
            dir.delete()
            FileUtils.symlink(targetPath, dir.absolutePath)
            return
        }
        if (dir.isDirectory) {
            val contents = dir.listFiles()
            if (contents == null || contents.isEmpty()) {
                dir.delete()
                FileUtils.symlink(targetPath, dir.absolutePath)
            }
        } else if (!dir.exists()) {
            FileUtils.symlink(targetPath, dir.absolutePath)
        }
    }
}
