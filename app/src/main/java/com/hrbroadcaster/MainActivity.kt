package com.hrbroadcaster

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.hrbroadcaster.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
    }

    private lateinit var binding: ActivityMainBinding
    private var receiverRegistered = false

    private val sampleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            Log.d(TAG, "sample received: ${intent?.action} bpm=${intent?.getIntExtra(HrBroadcastService.EXTRA_BPM, -1)}")
            if (intent?.action != HrBroadcastService.ACTION_SAMPLE) return

            intent.getStringExtra(HrBroadcastService.EXTRA_STATUS)?.let { status ->
                binding.statusText.text = status
            }
            intent.getIntExtra(HrBroadcastService.EXTRA_BPM, -1).takeIf { it >= 0 }?.let { bpm ->
                binding.bpmValue.text = if (bpm > 0) bpm.toString() else "--"
            }
            intent.getStringExtra(HrBroadcastService.EXTRA_IBI)?.let { ibi ->
                binding.ibiValue.text =
                    if (ibi.isNotEmpty()) "$ibi ms" else getString(R.string.no_rr_yet)
            }
            intent.getIntExtra(HrBroadcastService.EXTRA_RR_COUNT, -1).takeIf { it >= 0 }?.let { n ->
                binding.rrCountValue.text = n.toString()
            }
            if (intent.hasExtra(HrBroadcastService.EXTRA_SUBSCRIBERS)) {
                binding.subscribersValue.text =
                    intent.getIntExtra(HrBroadcastService.EXTRA_SUBSCRIBERS, 0).toString()
            }
        }
    }

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val allGranted = requiredPermissions().all {
                result[it] == true || ContextCompat.checkSelfPermission(this, it) ==
                    PackageManager.PERMISSION_GRANTED
            }
            binding.statusText.text =
                if (allGranted) getString(R.string.permissions_ok) else getString(R.string.permissions_missing)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toggleButton.setOnClickListener {
            if (isServiceRunning()) {
                stopBroadcasting()
            } else {
                requestPermissionThenStart()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!receiverRegistered) {
            Log.d(TAG, "registering sample receiver")
            ContextCompat.registerReceiver(
                this,
                sampleReceiver,
                IntentFilter(HrBroadcastService.ACTION_SAMPLE),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
        updateUiState()
        updateScreenOn()
    }

    override fun onStop() {
        if (receiverRegistered) {
            unregisterReceiver(sampleReceiver)
            receiverRegistered = false
        }
        super.onStop()
    }

    private fun requestPermissionThenStart() {
        val needed = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isEmpty()) {
            startBroadcasting()
        } else {
            requestPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startBroadcasting() {
        val intent = Intent(this, HrBroadcastService::class.java)
            .setAction(HrBroadcastService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        binding.toggleButton.setText(R.string.stop_broadcast)
        binding.statusText.text = getString(R.string.starting)
        updateScreenOn()
    }

    private fun stopBroadcasting() {
        startService(
            Intent(this, HrBroadcastService::class.java)
                .setAction(HrBroadcastService.ACTION_STOP)
        )
        binding.toggleButton.setText(R.string.start_broadcast)
        binding.statusText.text = getString(R.string.stopped)
        updateScreenOn()
    }

    private fun updateScreenOn() {
        if (isServiceRunning()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun isServiceRunning(): Boolean {
        val manager = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        return manager.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == HrBroadcastService::class.java.name
        }
    }

    private fun updateUiState() {
        binding.toggleButton.setText(
            if (isServiceRunning()) R.string.stop_broadcast else R.string.start_broadcast
        )
    }

    private fun requiredPermissions(): List<String> {
        val list = mutableListOf(Manifest.permission.BODY_SENSORS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list += Manifest.permission.BLUETOOTH_ADVERTISE
            list += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.POST_NOTIFICATIONS
        }
        return list
    }
}