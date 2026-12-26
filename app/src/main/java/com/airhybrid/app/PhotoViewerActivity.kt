package com.airhybrid.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.airhybrid.app.core.MediaSaveHelper
import java.io.File

/**
 * Full-screen photo viewer with explicit one-tap Save to Gallery (MediaStore Scoped Storage).
 */
class PhotoViewerActivity : AppCompatActivity() {

    private lateinit var photoFile: File
    private var photoName: String = ""

    private val legacyWriteLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) performSave()
        else Toast.makeText(this, "Storage permission required to save", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_photo_viewer)

        val path = intent.getStringExtra(EXTRA_PATH).orEmpty()
        photoName = intent.getStringExtra(EXTRA_NAME).orEmpty().ifBlank { "Photo" }
        photoFile = File(path)

        findViewById<TextView>(R.id.tvPhotoTitle).text = photoName
        findViewById<android.view.View>(R.id.btnPhotoBack).setOnClickListener { finish() }
        findViewById<android.view.View>(R.id.btnPhotoSave).setOnClickListener { requestSave() }

        val iv = findViewById<ImageView>(R.id.ivFullPhoto)
        if (photoFile.exists()) {
            val bmp = runCatching { BitmapFactory.decodeFile(photoFile.absolutePath) }.getOrNull()
            if (bmp != null) {
                iv.setImageBitmap(bmp)
            } else {
                Toast.makeText(this, "Unable to open photo", Toast.LENGTH_SHORT).show()
                finish()
            }
        } else {
            Toast.makeText(this, "Photo file not found", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun requestSave() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            legacyWriteLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        performSave()
    }

    private fun performSave() {
        val ok = MediaSaveHelper.saveImageToGallery(this, photoFile, photoName)
        Toast.makeText(
            this,
            if (ok) "Saved to Gallery" else "Failed to save image",
            Toast.LENGTH_SHORT
        ).show()
    }

    companion object {
        private const val EXTRA_PATH = "photo_path"
        private const val EXTRA_NAME = "photo_name"

        fun start(context: Context, path: String, name: String) {
            val intent = Intent(context, PhotoViewerActivity::class.java).apply {
                putExtra(EXTRA_PATH, path)
                putExtra(EXTRA_NAME, name)
            }
            context.startActivity(intent)
        }
    }
}
