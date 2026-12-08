package com.winlator.cmod.core

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.DragEvent
import android.view.View
import android.widget.Toast
import com.winlator.cmod.container.Container

/**
 * Android -> Wine drag-and-drop bridge for Samsung DeX & Android split-screen.
 *
 * Accepts Android DragEvent drops onto the XServer surface, requests transient DragAndDropPermissions,
 * copies dropped files/text onto Wine Desktop, and places the dropped Windows path into the clipboard
 * while notifying the active Wine session.
 *
 * Outbound Wine -> Android drag-and-drop is not possible on Android because View.startDragAndDrop()
 * requires an active system-owned Android touch gesture; Winlator 11 provides Windows Explorer's
 * right-click "Share to Android" action and WinlatorFilesProvider as the outbound equivalent.
 */
object Win11XdndBridge {
    private const val TAG = "Win11XdndBridge"

    @JvmStatic
    fun attachDropTarget(
        activity: Activity,
        targetView: View,
        containerProvider: () -> Container?,
        onImported: (count: Int, summary: String) -> Unit
    ) {
        targetView.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> true
                DragEvent.ACTION_DRAG_ENTERED,
                DragEvent.ACTION_DRAG_LOCATION,
                DragEvent.ACTION_DRAG_EXITED,
                DragEvent.ACTION_DRAG_ENDED -> true
                DragEvent.ACTION_DROP -> {
                    val container = containerProvider() ?: return@setOnDragListener false
                    val clip = event.clipData ?: return@setOnDragListener false
                    val dropPerms = runCatching { activity.requestDragAndDropPermissions(event) }.getOrNull()
                    try {
                        val uris = mutableListOf<Uri>()
                        val textParts = mutableListOf<String>()
                        for (i in 0 until clip.itemCount) {
                            val item = clip.getItemAt(i)
                            val uri = item.uri
                            if (uri != null) {
                                uris.add(uri)
                            } else {
                                item.text?.toString()?.takeIf { it.isNotBlank() }?.let { textParts.add(it) }
                            }
                        }

                        var importedCount = 0
                        var lastPath = ""
                        if (uris.isNotEmpty()) {
                            val files = Win11FileShareManager.importUrisToDesktop(activity, container, uris)
                            importedCount += files.size
                            if (files.isNotEmpty()) {
                                lastPath = "C:\\users\\xuser\\Desktop\\${files.last().name}"
                            }
                        }
                        if (textParts.isNotEmpty()) {
                            val combined = textParts.joinToString("\n")
                            val saved = Win11FileShareManager.writeSharedTextToDesktop(container, combined, "DroppedText")
                            if (saved != null) {
                                importedCount++
                                lastPath = "C:\\users\\xuser\\Desktop\\${saved.name}"
                            }
                            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("Dropped Text", combined))
                        }

                        if (importedCount > 0) {
                            val msg = "Dropped $importedCount item(s) onto Wine Desktop"
                            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                            onImported(importedCount, lastPath.ifBlank { msg })
                        }
                        importedCount > 0
                    } catch (t: Throwable) {
                        Log.w(TAG, "XDND drop handling failed: ${t.message}")
                        false
                    } finally {
                        runCatching { dropPerms?.release() }
                    }
                }
                else -> false
            }
        }
    }
}
