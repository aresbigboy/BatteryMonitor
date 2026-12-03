package com.battery.monitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.battery.monitor.db.BatteryDbHelper
import com.battery.monitor.db.PowerSample
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 前台采样服务: 每 [SAMPLE_INTERVAL_S] 秒读一次电池信息, 写入 SQLite.
 * App 退到后台/被杀前由本服务持续积累 24h 历史.
 */
class SamplingService : Service() {

    companion object {
        const val TAG = "SamplingService"
        const val CHANNEL_ID = "battery_monitor_sampling"
        const val NOTI_ID = 1001
        const val SAMPLE_INTERVAL_S = 60L
        const val READS_PER_SAMPLE = 3   // 每次采样连续读3次取中位数, 剔除尖刺
        const val READ_GAP_MS = 2000L

        fun start(ctx: Context) {
            val i = Intent(ctx, SamplingService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }
    }

    private lateinit var db: BatteryDbHelper
    @Volatile private var lastFullCharged = false
    @Volatile private var chargedSinceMarker = false   // 距上次"已充满"标记后是否真的充过电
    private var scheduler: ScheduledExecutorService? = null

    override fun onCreate() {
        super.onCreate()
        db = BatteryDbHelper(this)
        createChannel()
        startForeground(NOTI_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (scheduler == null) {
            scheduler = Executors.newSingleThreadScheduledExecutor()
            scheduler!!.scheduleAtFixedRate({
                try {
                    // 连续读3次取中位数, 剔除传感器尖刺
                    val powers = ArrayList<Float>(READS_PER_SAMPLE)
                    var lastV = 0; var lastI = 0f; var lastT = 0f
                    var fullCharged = false
                    var charging = false
                    var currentValid = true
                    repeat(READS_PER_SAMPLE) { i ->
                        val info = BatteryReader.read(this)
                        powers.add(info.powerMw)
                        lastV = info.voltageMv; lastI = info.currentMa; lastT = info.temperatureC
                        fullCharged = info.isFullCharged
                        charging = info.statusIsCharging
                        currentValid = info.currentValid
                        if (i < READS_PER_SAMPLE - 1) Thread.sleep(READ_GAP_MS)
                    }
                    // 电流读数不可信时直接丢弃本次采样, 不污染历史
                    if (!currentValid) return@scheduleAtFixedRate
                    // 100% 电插着充电器时: 刚进入充满写一条标记点, 之后跳过
                    if (fullCharged) {
                        // 中间真的充过电才写标记, 避免拔下再插上一次就多一个"已充满"点
                        if (!lastFullCharged && chargedSinceMarker) {
                            db.insert(
                                PowerSample(
                                    ts = System.currentTimeMillis(),
                                    powerMw = 0f,
                                    voltageMv = lastV,
                                    currentMa = 0f,
                                    tempC = lastT,
                                    marker = "full"
                                )
                            )
                            chargedSinceMarker = false
                        }
                        lastFullCharged = true
                        return@scheduleAtFixedRate
                    }
                    lastFullCharged = false
                    if (charging) chargedSinceMarker = true
                    powers.sort()
                    val medianPower = powers[powers.size / 2]
                    db.insert(
                        PowerSample(
                            ts = System.currentTimeMillis(),
                            powerMw = medianPower,
                            voltageMv = lastV,
                            currentMa = lastI,
                            tempC = lastT
                        )
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "sample failed", t)
                }
            }, 0, SAMPLE_INTERVAL_S, TimeUnit.SECONDS)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scheduler?.shutdownNow()
        scheduler = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "电池采样服务",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "持续记录电池功率历史"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        // 点击通知栏打开主界面: 复用已有任务栈, 不在新任务里重开
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val contentPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            piFlags
        )
        return b
            .setContentTitle("电池监控运行中")
            .setContentText("正在记录功率历史 · 点击查看")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentIntent(contentPi)
            .setOngoing(true)
            .build()
    }
}
