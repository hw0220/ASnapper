package com.asnapper.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.asnapper.app.ASnapperApp
import com.asnapper.app.R
import com.asnapper.app.ui.MainActivity
import com.asnapper.app.xposed.ASnapperBridgeProtocol
import com.asnapper.app.xposed.LSPosedBridgeClient
import kotlin.math.sqrt

class ASnapperForegroundService : Service(), SensorEventListener {

    private var sensorManager: SensorManager? = null
    private var lastShakeTime = 0L

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundSafe()
        syncShakeSensor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafe()
        val app = ASnapperApp.from(this)
        when (intent?.action) {
            ASnapperBridgeProtocol.ACTION_GESTURE_SWIPE_CAPTURE -> {
                LSPosedBridgeClient.ackGestureSwipeAsync()
                vibrateLight()
                app.triggerGestureSwipeCapture(extraDelayMs = 0L)
            }
            ACTION_CAPTURE -> {
                app.dismissNotificationShade()
                app.triggerScreenshot(extraDelayMs = 380L)
            }
            ACTION_UNLOCK_ALL -> {
                app.pinManager.unlockAllPins()
            }
            ACTION_SHOW_PINS -> {
                app.pinManager.showAllPins()
            }
            ACTION_CLOSE_ALL -> {
                app.pinManager.closeAllPins()
            }
            ACTION_UPDATE -> {
                syncShakeSensor()
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, buildNotification())
            }
            else -> {
                syncShakeSensor()
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, buildNotification())
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        sensorManager?.unregisterListener(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundSafe() {
        try {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Throwable) {
            // Do not crash cold background wakeup on Android 15–17 if FGS promotion is restricted;
            // GestureCaptureActivity fallback will still deliver the screenshot cleanly.
        }
    }

    private fun syncShakeSensor() {
        val app = ASnapperApp.from(this)
        if (sensorManager == null) {
            sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        }
        sensorManager?.unregisterListener(this)
        if (app.prefs.shakeToCapture) {
            val accel = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (accel != null) {
                sensorManager?.registerListener(this, accel, SensorManager.SENSOR_DELAY_UI)
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val gForce = sqrt((x * x + y * y + z * z).toDouble()) / SensorManager.GRAVITY_EARTH
        val now = System.currentTimeMillis()
        if (gForce > 2.6 && now - lastShakeTime > 1800L) {
            lastShakeTime = now
            ASnapperApp.from(this).triggerScreenshot()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "ASnapper 后台守护",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持手势截屏和悬浮贴图稳定运行"
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val app = ASnapperApp.from(this)
        val pinCount = app.pinManager.pinCount()
        val lockedCount = app.pinManager.lockedPinCount()

        val openAppIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val captureIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ASnapperForegroundService::class.java).setAction(ACTION_CAPTURE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val statusText = buildString {
            if (pinCount > 0) append("当前贴图：$pinCount 张") else append("双指下滑截屏待命中")
            if (lockedCount > 0) append("（$lockedCount 张已锁定穿透）")
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_screenshot)
            .setContentTitle("ASnapper 运行中")
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "立即截屏", captureIntent)

        val needShowAction = pinCount > 0 &&
            (app.pinManager.isTemporarilyHidden() || app.pinManager.dockedPinCount() > 0)

        if (needShowAction) {
            val showIntent = PendingIntent.getService(
                this, 4,
                Intent(this, ASnapperForegroundService::class.java).setAction(ACTION_SHOW_PINS),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, "显示贴图", showIntent)
        }

        if (lockedCount > 0) {
            val unlockIntent = PendingIntent.getService(
                this, 2,
                Intent(this, ASnapperForegroundService::class.java).setAction(ACTION_UNLOCK_ALL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, "解锁全部", unlockIntent)
        } else if (pinCount > 0) {
            val closeIntent = PendingIntent.getService(
                this, 3,
                Intent(this, ASnapperForegroundService::class.java).setAction(ACTION_CLOSE_ALL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, "关闭全部贴图", closeIntent)
        }

        return builder.build()
    }

    private fun vibrateLight() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                v.vibrate(VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val CHANNEL_ID = "asnapper_running_channel"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_CAPTURE = "com.asnapper.app.ACTION_CAPTURE"
        const val ACTION_UNLOCK_ALL = "com.asnapper.app.ACTION_UNLOCK_ALL"
        const val ACTION_SHOW_PINS = "com.asnapper.app.ACTION_SHOW_PINS"
        const val ACTION_CLOSE_ALL = "com.asnapper.app.ACTION_CLOSE_ALL"
        const val ACTION_UPDATE = "com.asnapper.app.ACTION_UPDATE"

        fun start(context: Context) {
            val intent = Intent(context, ASnapperForegroundService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun updateNotification(context: Context) {
            val intent = Intent(context, ASnapperForegroundService::class.java).setAction(ACTION_UPDATE)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
            }
        }
    }
}
