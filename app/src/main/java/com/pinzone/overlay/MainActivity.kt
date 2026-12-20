package com.pinzone.overlay

import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private lateinit var mpm: MediaProjectionManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 120, 60, 60)
        }

        root.addView(Button(this).apply {
            text = "1. Дать overlay-разрешение"
            setOnClickListener {
                startActivity(Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName")))
            }
        })

        root.addView(Button(this).apply {
            text = "2. Проверить Shizuku"
            setOnClickListener {
                val ok = try {
                    Shizuku.pingBinder() &&
                    Shizuku.checkSelfPermission() ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                } catch (_: Throwable) { false }
                Toast.makeText(this@MainActivity,
                    if (ok) "Shizuku работает" else "Shizuku НЕ работает — запусти его",
                    Toast.LENGTH_LONG).show()
            }
        })

        root.addView(Button(this).apply {
            text = "3. СТАРТ (ESP + Aim)"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    Toast.makeText(this@MainActivity,
                        "Сначала нажми кнопку 1", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                startActivityForResult(mpm.createScreenCaptureIntent(), 1001)
            }
        })

        setContentView(root)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001 && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, OverlayService::class.java).apply {
                putExtra("code", resultCode)
                putExtra("data", data)
            }
            startForegroundService(i)
            moveTaskToBack(true)
        }
    }
}
