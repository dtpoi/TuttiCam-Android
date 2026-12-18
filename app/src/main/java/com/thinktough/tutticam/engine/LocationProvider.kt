package com.thinktough.tutticam.engine

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper

/** 仅在拍摄会话内订阅系统定位。主线程接收定位，编码线程按曝光时间读取。 */
class LocationProvider(private val context: Context) : LocationListener {
    private val manager = context.getSystemService(LocationManager::class.java)
    private val history = LocationHistory()
    private var running = false

    val precise: Boolean
        get() = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    val authorized: Boolean
        get() = precise || context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun fixAt(exposureNanos: Long): Location? = if (authorized) history.at(exposureNanos) else null

    @SuppressLint("MissingPermission")
    fun start() {
        if (running || !authorized || manager == null) return
        val providers = buildList {
            add(LocationManager.GPS_PROVIDER)
            if (Build.VERSION.SDK_INT >= 31) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }
        for (provider in providers) {
            // 不设最小移动距离，缓慢移动和原地拍摄时也要拿到新时间戳。定位服务重新开启后自动恢复。
            val registered = runCatching {
                manager.requestLocationUpdates(provider, 500L, 0f, this, Looper.getMainLooper())
            }.isSuccess
            if (!registered) continue
            running = true
            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()?.let(::onLocationChanged)
        }
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching { manager?.removeUpdates(this) }
        history.clear()
    }

    override fun onLocationChanged(location: Location) {
        if (running) history.add(location, MonoClock.nanos())
    }

    @Deprecated("系统旧回调")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
    override fun onProviderEnabled(provider: String) = Unit
    override fun onProviderDisabled(provider: String) = history.remove(provider)
}

/** 帧和定位都使用 elapsedRealtimeNanos。保留一小段历史，避免编码排队时读到快门之后的位置。 */
internal class LocationHistory {
    private val samples = ArrayDeque<Location>()

    @Synchronized
    fun add(location: Location, now: Long) {
        if (location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0) return
        val time = location.elapsedRealtimeNanos
        if (time <= 0 || now - time !in 0L..MAX_AGE_NS) return
        samples.removeAll { now - it.elapsedRealtimeNanos > HISTORY_NS }
        samples.addLast(Location(location))
    }

    @Synchronized
    fun at(exposureNanos: Long): Location? {
        // 各来源可能乱序到达。先按测量时间找最新点，避免静止的网络定位覆盖正在移动的 GPS。
        val valid = samples.filter { exposureNanos - it.elapsedRealtimeNanos in 0L..MAX_AGE_NS }
        val newest = valid.maxByOrNull { it.elapsedRealtimeNanos } ?: return null
        val gps = valid.filter { it.provider == LocationManager.GPS_PROVIDER }.maxByOrNull { it.elapsedRealtimeNanos }
        val selected = if (gps != null && newest.elapsedRealtimeNanos - gps.elapsedRealtimeNanos <= GPS_PRIORITY_NS) gps else newest
        return Location(selected)
    }

    @Synchronized
    fun remove(provider: String) {
        samples.removeAll { it.provider == provider }
    }

    @Synchronized
    fun clear() = samples.clear()

    private companion object {
        const val MAX_AGE_NS = 3_000_000_000L
        const val GPS_PRIORITY_NS = 1_500_000_000L
        const val HISTORY_NS = 15_000_000_000L
    }
}
