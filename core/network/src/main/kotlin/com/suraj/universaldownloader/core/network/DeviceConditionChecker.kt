package com.suraj.universaldownloader.core.network

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import com.suraj.universaldownloader.core.common.Clock
import com.suraj.universaldownloader.core.model.AppSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Calendar
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NetworkSnapshot(
    val isOnline: Boolean,
    val isUnmetered: Boolean,
    val isMetered: Boolean,
)

interface DeviceConditionChecker {
    val networkState: StateFlow<NetworkSnapshot>
    fun currentNetworkSnapshot(): NetworkSnapshot
    fun isBatteryLow(): Boolean
    fun isWithinScheduleWindow(settings: AppSettings): Boolean
    fun evaluatePauseReason(settings: AppSettings): String?
}

@Singleton
class AndroidDeviceConditionChecker @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clock: Clock,
) : DeviceConditionChecker {

    private val connectivityManager: ConnectivityManager? =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _networkState = MutableStateFlow(queryNetworkSnapshot())
    override val networkState: StateFlow<NetworkSnapshot> = _networkState.asStateFlow()

    init {
        registerCallbackSafely()
    }

    private fun registerCallbackSafely() {
        val cm = connectivityManager ?: return
        try {
            cm.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        _networkState.value = queryNetworkSnapshot()
                    }

                    override fun onLost(network: Network) {
                        _networkState.value = queryNetworkSnapshot()
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities,
                    ) {
                        _networkState.value = capabilitiesToSnapshot(networkCapabilities)
                    }
                },
            )
        } catch (_: Throwable) {
            // Safe fallback if test/OEM environment refuses callback registration
        }
    }

    override fun currentNetworkSnapshot(): NetworkSnapshot {
        val snap = queryNetworkSnapshot()
        _networkState.value = snap
        return snap
    }

    private fun queryNetworkSnapshot(): NetworkSnapshot {
        val cm = connectivityManager ?: return NetworkSnapshot(isOnline = true, isUnmetered = true, isMetered = false)
        return try {
            val active = cm.activeNetwork
                ?: return NetworkSnapshot(isOnline = false, isUnmetered = false, isMetered = false)
            val caps = cm.getNetworkCapabilities(active)
                ?: return NetworkSnapshot(isOnline = false, isUnmetered = false, isMetered = false)
            capabilitiesToSnapshot(caps)
        } catch (_: SecurityException) {
            NetworkSnapshot(isOnline = true, isUnmetered = true, isMetered = false)
        }
    }

    private fun capabilitiesToSnapshot(caps: NetworkCapabilities): NetworkSnapshot {
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val notMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !cmIsActiveNetworkMetered()
        return NetworkSnapshot(
            isOnline = hasInternet,
            isUnmetered = hasInternet && notMetered,
            isMetered = hasInternet && !notMetered,
        )
    }

    private fun cmIsActiveNetworkMetered(): Boolean =
        try {
            connectivityManager?.isActiveNetworkMetered == true
        } catch (_: Throwable) {
            false
        }

    override fun isBatteryLow(): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (powerManager?.isPowerSaveMode == true) return true
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        if (charging) return false
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return false
        val pct = (level * 100) / scale
        return pct <= LOW_BATTERY_THRESHOLD_PCT
    }

    override fun isWithinScheduleWindow(settings: AppSettings): Boolean {
        if (!settings.scheduleEnabled) return true
        val cal = Calendar.getInstance(TimeZone.getDefault()).apply {
            timeInMillis = clock.nowEpochMillis()
        }
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val start = settings.scheduleStartHour.coerceIn(0, 23)
        val end = settings.scheduleEndHour.coerceIn(0, 23)
        return if (start == end) {
            true
        } else if (start < end) {
            hour in start until end
        } else {
            hour >= start || hour < end
        }
    }

    override fun evaluatePauseReason(settings: AppSettings): String? {
        val net = currentNetworkSnapshot()
        if (!net.isOnline) {
            return "Waiting for network connection"
        }
        if ((settings.wifiOnly || !settings.allowMobileData) && !net.isUnmetered) {
            return "Paused: Wi-Fi-only mode enabled (current connection is metered)"
        }
        if (settings.pauseOnLowBattery && isBatteryLow()) {
            return "Paused: Battery low or Battery Saver active"
        }
        if (!isWithinScheduleWindow(settings)) {
            return "Paused: Outside scheduled window (${settings.scheduleStartHour}:00–${settings.scheduleEndHour}:00)"
        }
        return null
    }

    companion object {
        private const val LOW_BATTERY_THRESHOLD_PCT = 15
    }
}
