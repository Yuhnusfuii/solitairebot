package com.yuhnusfuii.solitairebot.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.yuhnusfuii.solitairebot.BuildConfig
import com.yuhnusfuii.solitairebot.R
import com.yuhnusfuii.solitairebot.databinding.ActivityMainBinding
import com.yuhnusfuii.solitairebot.service.BotForegroundService
import com.yuhnusfuii.solitairebot.service.SolitaireAccessibilityService
import com.yuhnusfuii.solitairebot.update.AppUpdater
import com.yuhnusfuii.solitairebot.update.ReleaseInfo
import com.yuhnusfuii.solitairebot.update.UpdateCheckResult
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(this, BotForegroundService::class.java).apply {
                action = BotForegroundService.ACTION_START
                putExtra(BotForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(BotForegroundService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, "Đã bật nút nổi! Mở game Solitaire nhé.", Toast.LENGTH_SHORT).show()
            updateUiState()
        } else {
            Toast.makeText(this, "Cần quyền chụp màn hình để bot nhìn thấy bài.", Toast.LENGTH_SHORT).show()
        }
    }

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tvVersion.text = "Phiên bản v${BuildConfig.VERSION_NAME} • Tự động cập nhật"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        binding.btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        binding.btnGrantAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(
                this,
                "Chọn 'Solitaire Bot Auto-Touch' và bật ON",
                Toast.LENGTH_LONG
            ).show()
        }

        binding.btnStartBot.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Hãy cấp quyền hiển thị trên ứng dụng khác trước.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!SolitaireAccessibilityService.isConnected) {
                Toast.makeText(this, "Hãy bật Trợ năng (Solitaire Bot Auto-Touch) trước.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            // Android 14+ offers "share one app" by default; the bot needs the whole screen
            val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                mpManager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                mpManager.createScreenCaptureIntent()
            }
            screenCaptureLauncher.launch(captureIntent)
        }

        binding.btnStopBot.setOnClickListener {
            stopService(Intent(this, BotForegroundService::class.java))
            updateUiState()
        }

        binding.btnCheckUpdate.setOnClickListener {
            checkForUpdates(silent = false)
        }

        // Silent auto-update check on launch
        checkForUpdates(silent = true)
    }

    override fun onResume() {
        super.onResume()
        updateUiState()
    }

    private fun updateUiState() {
        val overlayOk = Settings.canDrawOverlays(this)
        binding.tvOverlayPermStatus.text = if (overlayOk) "✓ Đã cấp" else "Chưa cấp"
        binding.tvOverlayPermStatus.setTextColor(
            ContextCompat.getColor(this, if (overlayOk) R.color.accent_green else R.color.accent_amber)
        )

        val accOk = SolitaireAccessibilityService.isConnected
        binding.tvAccessibilityStatus.text = if (accOk) "✓ Đang bật" else "Chưa bật"
        binding.tvAccessibilityStatus.setTextColor(
            ContextCompat.getColor(this, if (accOk) R.color.accent_green else R.color.accent_amber)
        )

        val running = BotForegroundService.isServiceActive
        binding.btnStopBot.visibility = if (running) View.VISIBLE else View.GONE
    }

    private fun checkForUpdates(silent: Boolean) {
        if (!silent) {
            binding.tvUpdateStatus.text = "Đang kiểm tra trên GitHub..."
            binding.btnCheckUpdate.isEnabled = false
        }

        lifecycleScope.launch {
            val result = AppUpdater.checkForUpdate()
            binding.btnCheckUpdate.isEnabled = true

            when (result) {
                is UpdateCheckResult.UpdateAvailable -> {
                    binding.tvUpdateStatus.text = "Có bản mới: ${result.release.tagName}"
                    showUpdateDialog(result.release)
                }

                is UpdateCheckResult.UpToDate -> {
                    binding.tvUpdateStatus.text = "✓ Đang ở bản mới nhất (v${result.currentVersion})"
                }

                is UpdateCheckResult.Error -> {
                    if (!silent) {
                        binding.tvUpdateStatus.text = "Lỗi: ${result.message}"
                    } else {
                        binding.tvUpdateStatus.text = "Phiên bản v${BuildConfig.VERSION_NAME}"
                    }
                }
            }
        }
    }

    private fun showUpdateDialog(release: ReleaseInfo) {
        val sizeMb = if (release.apkSizeBytes > 0) {
            String.format("%.1f MB", release.apkSizeBytes / (1024f * 1024f))
        } else {
            ""
        }
        val notes = release.body.ifBlank { "Cải thiện độ ổn định và tốc độ nhận diện bài." }
        AlertDialog.Builder(this)
            .setTitle("Có bản cập nhật ${release.tagName}")
            .setMessage("$notes\n\n$sizeMb".trim())
            .setPositiveButton("Tải & Cài đặt") { _, _ ->
                startUpdateDownload(release)
            }
            .setNegativeButton("Để sau", null)
            .show()
    }

    private fun startUpdateDownload(release: ReleaseInfo) {
        if (!AppUpdater.canInstallPackages(this)) {
            Toast.makeText(
                this,
                "Hãy cho phép cài đặt ứng dụng từ nguồn này để tự cập nhật.",
                Toast.LENGTH_LONG
            ).show()
            AppUpdater.openInstallPermissionSettings(this)
            return
        }

        binding.progressUpdate.visibility = View.VISIBLE
        binding.progressUpdate.progress = 0
        binding.btnCheckUpdate.isEnabled = false
        binding.tvUpdateStatus.text = "Đang tải ${release.tagName}... 0%"

        lifecycleScope.launch {
            val result = AppUpdater.downloadApk(this@MainActivity, release) { pct ->
                binding.progressUpdate.progress = pct
                binding.tvUpdateStatus.text = "Đang tải ${release.tagName}... $pct%"
            }

            binding.btnCheckUpdate.isEnabled = true
            result.onSuccess { file ->
                binding.tvUpdateStatus.text = "Tải xong! Đang mở trình cài đặt..."
                AppUpdater.installApk(this@MainActivity, file)
            }.onFailure { err ->
                binding.progressUpdate.visibility = View.GONE
                binding.tvUpdateStatus.text = "Tải lỗi: ${err.message}"
                Toast.makeText(this@MainActivity, "Tải lỗi: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }
}
