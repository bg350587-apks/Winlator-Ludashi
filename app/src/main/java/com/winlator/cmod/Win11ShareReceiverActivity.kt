package com.winlator.cmod

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.winlator.cmod.container.ContainerManager
import com.winlator.cmod.core.Win11FileShareManager
import java.util.concurrent.Executors

/**
 * Accepts Android Share Sheet (ACTION_SEND, ACTION_SEND_MULTIPLE) and Open-With (ACTION_VIEW)
 * intents and copies the shared files directly onto the active or default container's Wine Desktop.
 */
class Win11ShareReceiverActivity : AppCompatActivity() {

    private val ioExecutor = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val incoming = intent
        if (incoming == null) {
            finish()
            return
        }

        ioExecutor.execute {
            val manager = ContainerManager(applicationContext)
            val containers = manager.containers
            val targetContainer = containers.firstOrNull()
            if (targetContainer == null) {
                runOnUiThread {
                    Toast.makeText(this, "Create a Winlator 11 container first to receive shared files.", Toast.LENGTH_LONG).show()
                    finish()
                }
                return@execute
            }

            val uris = extractUris(incoming)
            var count = 0
            if (uris.isNotEmpty()) {
                val imported = Win11FileShareManager.importUrisToDesktop(applicationContext, targetContainer, uris)
                count = imported.size
            } else if (Intent.ACTION_SEND == incoming.action) {
                val sharedText = incoming.getStringExtra(Intent.EXTRA_TEXT)
                val subject = incoming.getStringExtra(Intent.EXTRA_SUBJECT)
                if (!sharedText.isNullOrBlank()) {
                    val file = Win11FileShareManager.writeSharedTextToDesktop(targetContainer, sharedText, subject)
                    if (file != null) count = 1
                }
            }

            runOnUiThread {
                val msg = if (count > 0) {
                    "Sent $count item(s) to ${targetContainer.name} Desktop"
                } else {
                    "Nothing to import into Winlator 11"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                if (count > 0) {
                    val launch = Intent(this, XServerDisplayActivity::class.java).apply {
                        putExtra("container_id", targetContainer.id)
                        addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    }
                    startActivity(launch)
                }
                finish()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ioExecutor.shutdownNow()
    }

    @Suppress("DEPRECATION")
    private fun extractUris(intent: Intent): List<Uri> {
        val result = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) result.add(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (list != null) result.addAll(list)
            }
            Intent.ACTION_VIEW -> {
                intent.data?.let { result.add(it) }
            }
        }
        return result
    }
}
