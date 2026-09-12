package com.hrbroadcaster

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import com.samsung.android.service.health.tracking.ConnectionListener
import com.samsung.android.service.health.tracking.HealthTracker
import com.samsung.android.service.health.tracking.HealthTrackerException
import com.samsung.android.service.health.tracking.HealthTrackingService
import com.samsung.android.service.health.tracking.data.DataPoint
import com.samsung.android.service.health.tracking.data.HealthTrackerType
import com.samsung.android.service.health.tracking.data.ValueKey
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Foreground service that:
 *  1. Reads BPM + IBI (R-R intervals) from the Samsung Health Sensor SDK
 *     (HEART_RATE_CONTINUOUS tracker).
 *  2. Broadcasts them over BLE as the standard Heart Rate Service (0x180D)
 *     with the Heart Rate Measurement characteristic (0x2A37).
 */
class HrBroadcastService : Service() {

    companion object {
        private const val TAG = "HrBroadcastService"
        const val ACTION_START = "com.hrbroadcaster.action.START"
        const val ACTION_STOP = "com.hrbroadcaster.action.STOP"
        const val ACTION_SAMPLE = "com.hrbroadcaster.action.SAMPLE"

        const val EXTRA_BPM = "bpm"
        const val EXTRA_IBI = "ibi"
        const val EXTRA_RR_COUNT = "rr_count"
        const val EXTRA_SUBSCRIBERS = "subscribers"
        const val EXTRA_STATUS = "status"

        private const val CHANNEL_ID = "hr_broadcast_channel"
        private const val NOTIFICATION_ID = 42
        private const val POLICY_RETRY_DELAY_MS = 10_000L

        // Bluetooth SIG assigned numbers.
        private val HEART_RATE_SERVICE_UUID: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
        private val HEART_RATE_MEASUREMENT_UUID: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
        private val CLIENT_CHARACTERISTIC_CONFIG_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private var healthTrackingService: HealthTrackingService? = null
    private var heartRateTracker: HealthTracker? = null

    private var bluetoothManager: BluetoothManager? = null
    private var gattServer: BluetoothGattServer? = null
    private var leAdvertiser: BluetoothLeAdvertiser? = null

    private val heartRateCharacteristic: BluetoothGattCharacteristic by lazy {
        BluetoothGattCharacteristic(
            HEART_RATE_MEASUREMENT_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            val cccd = BluetoothGattDescriptor(
                CLIENT_CHARACTERISTIC_CONFIG_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
            addDescriptor(cccd)
        }
    }

    private val subscribedDevices = ConcurrentHashMap<String, Boolean>()
    private var latestSample = HeartRateSample.EMPTY

    private val retryHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null

    private val trackerListener = object : HealthTracker.TrackerEventListener {
        override fun onDataReceived(dataPoints: List<DataPoint>) {
            retryHandler.removeCallbacksAndMessages(null)
            for (dp in dataPoints) {
                val bpm = dp.getValue(ValueKey.HeartRateSet.HEART_RATE) as? Int ?: continue
                val hrStatus = dp.getValue(ValueKey.HeartRateSet.HEART_RATE_STATUS) as? Int ?: 0
                val ibiValues = (dp.getValue(ValueKey.HeartRateSet.IBI_LIST) as? List<*>)?.filterIsInstance<Int>()
                val ibiStatuses = (dp.getValue(ValueKey.HeartRateSet.IBI_STATUS_LIST) as? List<*>)?.filterIsInstance<Int>()

                // Only include IBI entries flagged as valid (status 0 = normal).
                val validRr = mutableListOf<Int>()
                if (!ibiValues.isNullOrEmpty() && !ibiStatuses.isNullOrEmpty()) {
                    for (i in ibiValues.indices) {
                        val status = if (i < ibiStatuses.size) ibiStatuses[i] else -1
                        if (status == 0) validRr.add(ibiValues[i])
                    }
                }

                publishSample(HeartRateSample(bpm = bpm, rrIntervalsMs = validRr, hrStatus = hrStatus))
            }
        }

        override fun onError(error: HealthTracker.TrackerError) {
            Log.w(TAG, "Tracker error: $error")
            val msg = if (error == HealthTracker.TrackerError.SDK_POLICY_ERROR) {
                "SDK policy denied. Enable Health Sensor Service Developer Mode " +
                    "or register a partner scope."
            } else {
                "Sensor error: $error"
            }
            broadcastStatus(msg)
            if (error == HealthTracker.TrackerError.SDK_POLICY_ERROR) {
                schedulePolicyRetry()
            }
        }

        override fun onFlushCompleted() {
            Log.d(TAG, "Flush completed")
        }
    }

    private val connectionListener = object : ConnectionListener {
        override fun onConnectionSuccess() {
            Log.i(TAG, "Connected to Samsung Health Tracking Service")
            val supported = healthTrackingService
                ?.getTrackingCapability()
                ?.getSupportHealthTrackerTypes()
                .orEmpty()
                .toList()
            Log.i(TAG, "Supported trackers: $supported")
            createHeartRateTracker()
        }

        override fun onConnectionEnded() {
            Log.i(TAG, "Connection to Health Tracking Service ended")
            broadcastStatus("Sensor service disconnected")
        }

        override fun onConnectionFailed(exception: HealthTrackerException) {
            Log.e(TAG, "Connection failed", exception)
            broadcastStatus("Sensor service connection failed")
        }
    }

    private fun createHeartRateTracker() {
        val supported = healthTrackingService
            ?.getTrackingCapability()
            ?.getSupportHealthTrackerTypes()
            .orEmpty()

        if (!supported.contains(HealthTrackerType.HEART_RATE_CONTINUOUS)) {
            broadcastStatus("HEART_RATE_CONTINUOUS tracker not available on this watch")
            return
        }

        try {
            runCatching { heartRateTracker?.unsetEventListener() }
            heartRateTracker = healthTrackingService
                ?.getHealthTracker(HealthTrackerType.HEART_RATE_CONTINUOUS)
            heartRateTracker?.setEventListener(trackerListener)
            broadcastStatus("Broadcasting (sensor active)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start heart rate tracking", e)
            broadcastStatus("Failed to start tracking: ${e.message}")
        }
    }

    private fun schedulePolicyRetry() {
        retryHandler.removeCallbacksAndMessages(null)
        retryHandler.postDelayed({
            if (healthTrackingService != null) {
                createHeartRateTracker()
                broadcastStatus("Retrying sensor provisioning…")
            }
        }, POLICY_RETRY_DELAY_MS)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startBroadcasting()
            ACTION_STOP -> stopSelf()
        }
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        setupBle()
    }

    override fun onDestroy() {
        retryHandler.removeCallbacksAndMessages(null)
        stopSensorTracking()
        stopAdvertising()
        closeGattServer()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------

    private fun startBroadcasting() {
        startForeground(NOTIFICATION_ID, buildNotification())
        broadcastStatus("Starting…")

        (getSystemService(Context.POWER_SERVICE) as PowerManager).let { pm ->
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:HrBroadcast")
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }

        if (healthTrackingService == null) {
            healthTrackingService = try {
                HealthTrackingService(connectionListener, this.applicationContext)
            } catch (t: Throwable) {
                Log.e(TAG, "Health SDK not available on this device", t)
                broadcastStatus("Samsung Health Sensor SDK unavailable")
                null
            }
        }
        healthTrackingService?.connectService()

        startAdvertising()
    }

    private fun stopSensorTracking() {
        heartRateTracker?.unsetEventListener()
        heartRateTracker = null
        healthTrackingService?.disconnectService()
        healthTrackingService = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    // ---------------------------------------------------------------------
    // BLE peripheral role
    // ---------------------------------------------------------------------

    private fun setupBle() {
        bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        gattServer = bluetoothManager?.openGattServer(this, gattServerCallback)

        val server = gattServer
        if (server == null) {
            broadcastStatus("BLE GATT server unavailable")
            return
        }

        val hrService = BluetoothGattService(
            HEART_RATE_SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )
        hrService.addCharacteristic(heartRateCharacteristic)
        server.addService(hrService)
    }

    private fun startAdvertising() {
        val adapter = bluetoothManager?.adapter ?: run {
            broadcastStatus("Bluetooth adapter unavailable")
            return
        }
        leAdvertiser = try {
            adapter.bluetoothLeAdvertiser
        } catch (e: Exception) {
            Log.e(TAG, "BLE advertising not supported", e)
            null
        }

        if (leAdvertiser == null) {
            broadcastStatus("BLE advertising not supported")
            return
        }

        if (adapter.name.isNullOrBlank() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            adapter.name = Build.MODEL
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        val advertiseData = AdvertiseData.Builder()
            .addServiceUuid(android.os.ParcelUuid(HEART_RATE_SERVICE_UUID))
            .build()

        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        leAdvertiser?.startAdvertising(settings, advertiseData, scanResponse, advertiseCallback)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            Log.i(TAG, "BLE advertising started")
            broadcastStatus("Advertising as Heart Rate Service")
        }

        override fun onStartFailure(errorCode: Int) {
            Log.e(TAG, "BLE advertising failed: $errorCode")
            broadcastStatus("Advertising failed ($errorCode)")
        }
    }

    private fun stopAdvertising() {
        leAdvertiser?.stopAdvertising(advertiseCallback)
        leAdvertiser = null
    }

    private fun closeGattServer() {
        gattServer?.clearServices()
        gattServer?.close()
        gattServer = null
        subscribedDevices.clear()
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(
            device: BluetoothDevice,
            status: Int,
            newState: Int
        ) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "Central connected: ${device.address}")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.i(TAG, "Central disconnected: ${device.address}")
                subscribedDevices.remove(device.address)
            }
            broadcastAnnotations()
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == HEART_RATE_MEASUREMENT_UUID) {
                val value = HeartRateMeasurementEncoder.encode(latestSample)
                gattServer?.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_SUCCESS,
                    offset,
                    value
                )
            } else {
                gattServer?.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_FAILURE,
                    offset,
                    null
                )
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            gattServer?.sendResponse(
                device,
                requestId,
                BluetoothGatt.GATT_SUCCESS,
                offset,
                descriptor.value
            )
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (descriptor.uuid == CLIENT_CHARACTERISTIC_CONFIG_UUID) {
                val enabled = value != null && value.size == 2 &&
                    (value[0].toInt() and 0x01) != 0
                subscribedDevices[device.address] = enabled
                val persisted = if (enabled) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                }
                descriptor.value = persisted
                gattServer?.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_SUCCESS,
                    offset,
                    null
                )
                broadcastAnnotations()
            } else {
                gattServer?.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_FAILURE,
                    offset,
                    null
                )
            }
        }
    }

    // ---------------------------------------------------------------------
    // Sample publication
    // ---------------------------------------------------------------------

    private fun publishSample(sample: HeartRateSample) {
        latestSample = sample
        val value = HeartRateMeasurementEncoder.encode(sample)

        val server = gattServer
        if (server != null) {
            heartRateCharacteristic.value = value
            for ((address, enabled) in subscribedDevices) {
                if (enabled) {
                    val device = bluetoothManager?.adapter
                        ?.getRemoteDevice(address)
                        ?: continue
                    runCatching {
                        server.notifyCharacteristicChanged(device, heartRateCharacteristic, false, value)
                    }
                }
            }
        }

        Log.d(TAG, "HR=${sample.bpm} IBI=${sample.rrIntervalsMs} (${sample.rrIntervalsMs.size} RR)")
        Log.d(TAG, "packet=${value.joinToString("") { "%02x".format(it) }}")
        sendSampleBroadcast(sample)
    }

    private fun sendSampleBroadcast(sample: HeartRateSample) {
        val intent = Intent(ACTION_SAMPLE).apply {
            setPackage(packageName)
            putExtra(EXTRA_BPM, sample.bpm)
            putExtra(EXTRA_IBI, StringBuffer().apply {
                sample.rrIntervalsMs.forEach { rr -> if (isNotEmpty()) append(", "); append(rr) }
            }.toString())
            putExtra(EXTRA_RR_COUNT, sample.rrIntervalsMs.size)
            addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
        }
        sendBroadcast(intent)
    }

    private fun broadcastAnnotations() {
        val intent = Intent(ACTION_SAMPLE).apply {
            setPackage(packageName)
            putExtra(EXTRA_SUBSCRIBERS, subscribedDevices.values.count { it })
            addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
        }
        sendBroadcast(intent)
    }

    private fun broadcastStatus(message: String) {
        Log.i(TAG, "Status: $message")
        val intent = Intent(ACTION_SAMPLE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS, message)
            addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
        }
        sendBroadcast(intent)
    }

    // ---------------------------------------------------------------------
    // Foreground notification
    // ---------------------------------------------------------------------

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Heart Rate Broadcast",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Continuously broadcasts heart rate and R-R intervals over BLE"
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Heart Rate Broadcasting")
            .setContentText("Serving Heart Rate Service (0x180D) over BLE")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .build()
    }
}