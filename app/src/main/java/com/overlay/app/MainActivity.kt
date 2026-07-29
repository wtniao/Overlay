package com.overlay.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.overlay.app.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var selectedImageUri: Uri? = null
    private var overlayService: OverlayService? = null
    private var isServiceBound = false
    private var overlayActive = false

    // 照片选择器
    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let {
            selectedImageUri = it
            showPreview(it)
            binding.infoSection.visibility = android.view.View.GONE
            binding.transparencySection.visibility = android.view.View.VISIBLE
            binding.sizeSection.visibility = android.view.View.VISIBLE
            binding.modeSection.visibility = android.view.View.VISIBLE
            binding.actionSection.visibility = android.view.View.VISIBLE
            binding.btnStartOverlay.isEnabled = true
            binding.tvStatus.text = getString(R.string.status_photo_ready)
        }
    }

    // 叠加权限请求（跳转设置后返回）
    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        checkOverlayPermission()
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as OverlayService.OverlayBinder
            overlayService = binder.getService()
            isServiceBound = true
            // 同步当前透明度/大小到浮动层
            overlayService?.setAlpha(binding.seekTransparency.progress / 100f)
            overlayService?.setSize(binding.seekSize.progress)
            // 监听把手拖动的大小变化，同步到 UI
            binder.setOnSizeChangedListener { percent ->
                binding.seekSize.progress = percent
                binding.tvSizeValue.text = "$percent%"
            }
            // 监听长按关闭叠加层，同步 UI
            binder.setOnClosedListener {
                runOnUiThread {
                    overlayActive = false
                    binding.btnStartOverlay.isEnabled = true
                    binding.btnStopOverlay.isEnabled = false
                    binding.tvStatus.text = getString(R.string.status_overlay_stopped)
                    binding.tvStatus.setTextColor(ContextCompat.getColor(this@MainActivity, android.R.color.darker_gray))
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            overlayService = null
            isServiceBound = false
            // 服务已停止 → 同步 UI 状态
            if (overlayActive) {
                overlayActive = false
                binding.btnStartOverlay.isEnabled = true
                binding.btnStopOverlay.isEnabled = false
                binding.tvStatus.text = getString(R.string.status_overlay_stopped)
                binding.tvStatus.setTextColor(ContextCompat.getColor(this@MainActivity, android.R.color.darker_gray))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupViews()
        checkPermissions()
    }

    override fun onResume() {
        super.onResume()
        OverlayService.isActivityVisible = true
    }

    override fun onPause() {
        super.onPause()
        OverlayService.isActivityVisible = false
    }

    private fun setupViews() {
        binding.btnPickPhoto.setOnClickListener {
            pickImageLauncher.launch("image/*")
        }

        // 透明度滑块 — 实时同步到浮动层（如果已启动）
        binding.seekTransparency.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvTransparencyValue.text = "$progress%"
                if (isServiceBound && overlayActive) {
                    overlayService?.setAlpha(progress / 100f)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // 大小滑块 — 实时同步到浮动层
        binding.seekSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvSizeValue.text = "$progress%"
                if (isServiceBound && overlayActive) {
                    overlayService?.setSize(progress)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.btnStartOverlay.setOnClickListener {
            val uri = selectedImageUri ?: return@setOnClickListener
            if (!checkOverlayPermission()) {
                requestOverlayPermission()
                return@setOnClickListener
            }
            startOverlay(uri)
        }

        binding.btnStopOverlay.setOnClickListener {
            stopOverlay()
        }

        // 叠加模式切换
        binding.chipGroupMode.setOnCheckedStateChangeListener { group, _ ->
            val modeId = group.checkedChipId
            val mode = when (modeId) {
                R.id.chipModeEdge -> OverlayService.MODE_EDGE
                R.id.chipModeInvert -> OverlayService.MODE_INVERT
                R.id.chipModeBlink -> OverlayService.MODE_GRAYSCALE
                else -> OverlayService.MODE_NORMAL
            }
            if (isServiceBound && overlayActive) {
                overlayService?.setMode(mode)
            }
        }
    }

    private fun checkPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_MEDIA_IMAGES)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(android.Manifest.permission.READ_MEDIA_IMAGES), 100)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE), 100)
            }
        }
        checkOverlayPermission()
    }

    private fun checkOverlayPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(this)
        } else {
            true
        }
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        binding.tvPermissionHint.visibility = android.view.View.VISIBLE
        overlayPermissionLauncher.launch(intent)
    }

    private fun showPreview(uri: Uri) {
        binding.previewContainer.visibility = android.view.View.VISIBLE
        binding.tvNoImage.visibility = android.view.View.GONE
        binding.imagePreview.setImageURI(uri)
    }

    private fun startOverlay(uri: Uri) {
        val intent = Intent(this, OverlayService::class.java).apply {
            data = uri
            putExtra("alpha", binding.seekTransparency.progress / 100f)
            putExtra("sizePercent", binding.seekSize.progress)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }

        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)

        overlayActive = true
        binding.btnStartOverlay.isEnabled = false
        binding.btnStopOverlay.isEnabled = true
        binding.tvStatus.text = getString(R.string.status_overlay_active)
        binding.tvStatus.setTextColor(ContextCompat.getColor(this, android.R.color.holo_green_dark))
        binding.tvPermissionHint.visibility = android.view.View.GONE

        Toast.makeText(this, R.string.toast_overlay_started, Toast.LENGTH_SHORT).show()
    }

    private fun stopOverlay() {
        if (isServiceBound) {
            unbindService(serviceConnection)
            isServiceBound = false
        }
        val intent = Intent(this, OverlayService::class.java)
        stopService(intent)
        overlayService = null

        overlayActive = false
        binding.btnStartOverlay.isEnabled = true
        binding.btnStopOverlay.isEnabled = false
        binding.tvStatus.text = getString(R.string.status_overlay_stopped)
        binding.tvStatus.setTextColor(ContextCompat.getColor(this, android.R.color.darker_gray))
    }

    override fun onDestroy() {
        if (isServiceBound) {
            unbindService(serviceConnection)
            isServiceBound = false
        }
        super.onDestroy()
    }
}
