package com.example.invaderwatcher

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File

class MainActivity : AppCompatActivity() {
    private lateinit var webhook: EditText
    private lateinit var list: TextView

    private val templatesDir get() = File(filesDir, "templates").apply { mkdirs() }

    private val pickImage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importTemplate(uri)
    }

    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            val i = Intent(this, CaptureService::class.java)
                .putExtra("code", r.resultCode)
                .putExtra("data", data)
            ContextCompat.startForegroundService(this, i)
            Toast.makeText(this, "Watching. Switch to Roblox.", Toast.LENGTH_LONG).show()
        }
    }

    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun button(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text
            setOnClickListener { onClick() }
            root.addView(this, ViewGroup.LayoutParams(-1, -2))
        }

        webhook = EditText(this).apply {
            hint = "Discord webhook URL (optional)"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setText(getSharedPreferences("cfg", Context.MODE_PRIVATE).getString("webhook", ""))
        }
        root.addView(webhook, ViewGroup.LayoutParams(-1, -2))

        list = TextView(this).apply { setPadding(0, pad, 0, pad) }
        root.addView(list)

        button("Add invader image (cropped screenshot)") { pickImage.launch(arrayOf("image/*")) }
        button("Clear all invader images") {
            templatesDir.listFiles()?.forEach { it.delete() }
            refreshList()
        }
        button("START watching") {
            getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
                .putString("webhook", webhook.text.toString().trim()).apply()
            if (templatesDir.listFiles().isNullOrEmpty()) {
                Toast.makeText(this, "Add at least one invader image first", Toast.LENGTH_LONG).show()
            } else {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }
        button("STOP") { stopService(Intent(this, CaptureService::class.java)) }

        setContentView(ScrollView(this).apply { addView(root) })
        refreshList()
    }

    private fun refreshList() {
        val names = templatesDir.listFiles()?.map { it.nameWithoutExtension } ?: emptyList()
        list.text = if (names.isEmpty()) "No invader images yet." else "Watching for:\n• " + names.joinToString("\n• ")
    }

    private fun importTemplate(uri: Uri) {
        var name = "invader_${System.currentTimeMillis()}"
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) name = c.getString(idx).substringBeforeLast('.')
            }
        }
        val bmp: Bitmap = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return
        File(templatesDir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        refreshList()
    }
}
