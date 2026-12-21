package id.rovadap.player.ui.usb

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import id.rovadap.core.audio.pipeline.DspEngineHolder
import id.rovadap.core.audio.usb.UsbLatencyProfile
import id.rovadap.core.audio.usb.UsbReceiverController
import id.rovadap.core.audio.usb.UsbReceiverStatus
import id.rovadap.core.audio.usb.UsbReceiverUiState
import id.rovadap.core.dap.HoldToExitStateMachine
import id.rovadap.player.R
import id.rovadap.player.databinding.ActivityUsbReceiverBinding
import id.rovadap.player.ui.dap.DapDspDialogFragment
import kotlinx.coroutines.launch

/**
 * Pure-black Dedicated PC USB Audio Receiver screen for streaming lossless PCM from Linux
 * over Micro-USB + `adb reverse` through RovaDAP's shared 32-bit float DSP engine.
 */
class UsbReceiverActivity : AppCompatActivity() {

    private lateinit var binding: ActivityUsbReceiverBinding
    private val handler = Handler(Looper.getMainLooper())
    private val unlockPocketMachine = HoldToExitStateMachine(800L)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        UsbReceiverController.start(this)
    }

    private val unlockPocketTick = object : Runnable {
        override fun run() {
            if (!unlockPocketMachine.isPressed) return
            val res = unlockPocketMachine.onTick(System.currentTimeMillis())
            if (res.completed) {
                binding.btnUsbUnlockPocket.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                setPocketDim(false)
                unlockPocketMachine.onRelease()
            } else {
                handler.postDelayed(this, 40L)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DspEngineHolder.ensureInitialized(this)
        UsbReceiverController.syncPreferences(this)

        binding = ActivityUsbReceiverBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupControls()
        observeState()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        binding.btnUsbBack.setOnClickListener { finish() }

        binding.btnToggleReceiver.setOnClickListener {
            val running = UsbReceiverController.state.value.isRunning()
            if (running) {
                UsbReceiverController.stop(this)
            } else {
                startReceiverWithNotificationCheck()
            }
        }

        binding.btnUsbEditPort.setOnClickListener { showEditPortDialog() }

        binding.btnLatencyLow.setOnClickListener {
            UsbReceiverController.setLatencyProfile(this, UsbLatencyProfile.LOW)
        }
        binding.btnLatencyBalanced.setOnClickListener {
            UsbReceiverController.setLatencyProfile(this, UsbLatencyProfile.BALANCED)
        }
        binding.btnLatencyStable.setOnClickListener {
            UsbReceiverController.setLatencyProfile(this, UsbLatencyProfile.STABLE)
        }

        binding.btnUsbDsp.setOnClickListener {
            if (supportFragmentManager.findFragmentByTag(TAG_DSP_DIALOG) == null) {
                DapDspDialogFragment().show(supportFragmentManager, TAG_DSP_DIALOG)
            }
        }

        binding.btnUsbBypass.setOnClickListener {
            DspEngineHolder.updateConfig { it.copy(bypass = !it.bypass) }
        }

        binding.btnUsbPocketLock.setOnClickListener {
            setPocketDim(true)
        }

        binding.btnUsbUnlockPocket.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    unlockPocketMachine.onPressDown(System.currentTimeMillis())
                    handler.removeCallbacks(unlockPocketTick)
                    handler.post(unlockPocketTick)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(unlockPocketTick)
                    unlockPocketMachine.onRelease()
                    true
                }
                else -> false
            }
        }
    }

    private fun startReceiverWithNotificationCheck() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        UsbReceiverController.start(this)
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    UsbReceiverController.state.collect { renderState(it) }
                }
                launch {
                    DspEngineHolder.dspConfig.collect { cfg ->
                        renderBypassState(cfg.bypass)
                    }
                }
            }
        }
    }

    private fun renderBypassState(bypass: Boolean) {
        if (bypass) {
            binding.tvUsbDspBadge.text = "BIT-TRANSPARENT (BYPASS)"
            binding.tvUsbDspBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_gold))
            binding.tvUsbDspBadge.setBackgroundResource(R.drawable.bg_badge_gold)
            binding.btnUsbBypass.text = "Bypass: ON"
        } else {
            binding.tvUsbDspBadge.text = "DSP ACTIVE"
            binding.tvUsbDspBadge.setTextColor(ContextCompat.getColor(this, R.color.signal_green))
            binding.tvUsbDspBadge.setBackgroundResource(R.drawable.bg_badge_green)
            binding.btnUsbBypass.text = "Bypass: OFF"
        }
    }

    private fun renderState(state: UsbReceiverUiState) {
        val port = state.port
        binding.btnUsbEditPort.text = "Port :$port"
        binding.btnUsbEditPort.isEnabled = !state.isRunning()
        binding.tvPcCommandHint.text = if (port == 48210) {
            "python3 tools/rovadap_usb_dac.py"
        } else {
            "python3 tools/rovadap_usb_dac.py --port $port"
        }
        binding.tvPcCommandSub.text =
            "Skrip otomatis menjalankan adb reverse localabstract:rovadap_pcm tcp:$port dan membuat virtual sink RovaDAP_USB_DAC di PC."

        when (state.status) {
            UsbReceiverStatus.OFF -> {
                binding.tvUsbStatus.text = "OFF"
                binding.tvUsbStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                binding.tvUsbStatusDetail.text = "127.0.0.1:$port (idle)"
                binding.btnToggleReceiver.text = "Start USB Audio Receiver"
                binding.cardPcCommand.visibility = View.VISIBLE
            }
            UsbReceiverStatus.WAITING_FOR_PC -> {
                binding.tvUsbStatus.text = "Waiting for PC (adb reverse :$port)"
                binding.tvUsbStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_gold))
                binding.tvUsbStatusDetail.text = state.lastError?.let {
                    "127.0.0.1:$port • Menunggu PC ($it)"
                } ?: "127.0.0.1:$port • Jalankan skrip PC lalu tunggu koneksi"
                binding.btnToggleReceiver.text = "Stop USB Audio Receiver"
                binding.cardPcCommand.visibility = View.VISIBLE
            }
            UsbReceiverStatus.STREAMING_LIVE -> {
                binding.tvUsbStatus.text = "STREAMING LIVE"
                binding.tvUsbStatus.setTextColor(ContextCompat.getColor(this, R.color.signal_green))
                binding.tvUsbStatusDetail.text =
                    "127.0.0.1:$port • ${state.channels}ch • ${state.latencyProfile.label}"
                binding.btnToggleReceiver.text = "Stop USB Audio Receiver"
                binding.cardPcCommand.visibility = View.GONE
            }
        }

        val formatDisplay = if (state.status == UsbReceiverStatus.STREAMING_LIVE) {
            "PCM ${state.inputEncodingLabel}"
        } else {
            "--"
        }
        binding.tvUsbFormat.text = formatDisplay
        binding.tvUsbSampleRate.text = state.formattedSampleRate()
        binding.tvUsbBitrate.text = state.formattedBitrate()
        binding.tvUsbLatency.text = if (state.status == UsbReceiverStatus.STREAMING_LIVE) {
            "~${state.estimatedLatencyMs} ms (buf ${state.bufferedMs} ms)"
        } else {
            "Target ${state.latencyProfile.targetMs} ms"
        }
        binding.tvUsbUnderruns.text = state.underrunCount.toString()
        binding.tvUsbOutputPath.text = state.outputPathLabel

        binding.tvUsbPocketStatus.text = if (state.status == UsbReceiverStatus.STREAMING_LIVE) {
            "STREAMING LIVE • ${state.formattedSampleRate()} • PCM ${state.inputEncodingLabel}\n" +
                "Buf ${state.bufferedMs} ms • Underruns ${state.underrunCount}"
        } else {
            state.status.label
        }

        highlightLatencyProfile(state.latencyProfile)
    }

    private fun highlightLatencyProfile(active: UsbLatencyProfile) {
        val gold = ContextCompat.getColor(this, R.color.accent_gold)
        val secondary = ContextCompat.getColor(this, R.color.text_secondary)
        binding.btnLatencyLow.setTextColor(if (active == UsbLatencyProfile.LOW) gold else secondary)
        binding.btnLatencyBalanced.setTextColor(if (active == UsbLatencyProfile.BALANCED) gold else secondary)
        binding.btnLatencyStable.setTextColor(if (active == UsbLatencyProfile.STABLE) gold else secondary)
    }

    private fun setPocketDim(dimmed: Boolean) {
        binding.usbPocketLockOverlay.visibility = if (dimmed) View.VISIBLE else View.GONE
        val lp = window.attributes
        lp.screenBrightness = if (dimmed) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    private fun showEditPortDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(UsbReceiverController.state.value.port.toString())
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Port TCP Loopback")
            .setMessage("Masukkan port untuk adb reverse (1024–65535):")
            .setView(input)
            .setPositiveButton("Simpan") { _, _ ->
                val parsed = input.text.toString().trim().toIntOrNull()
                if (parsed == null || parsed !in 1024..65535) {
                    Toast.makeText(this, "Port tidak valid (1024–65535)", Toast.LENGTH_SHORT).show()
                } else {
                    UsbReceiverController.savePort(this, parsed)
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    companion object {
        private const val TAG_DSP_DIALOG = "usb_dsp_dialog"
    }
}
