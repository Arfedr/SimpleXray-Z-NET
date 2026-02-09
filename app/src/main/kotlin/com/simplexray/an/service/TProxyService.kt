package com.simplexray.an.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.simplexray.an.BuildConfig
import com.simplexray.an.R
import com.simplexray.an.activity.MainActivity
import com.simplexray.an.common.ConfigUtils
import com.simplexray.an.common.ConfigUtils.extractPortsFromJson
import com.simplexray.an.common.FileUtils
import com.simplexray.an.data.source.LogFileManager
import com.simplexray.an.prefs.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.ServerSocket
import kotlin.concurrent.Volatile
import kotlin.system.exitProcess
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

class TProxyService : VpnService() {
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())
    private val logBroadcastBuffer: MutableList<String> = mutableListOf()
    private val broadcastLogsRunnable = Runnable {
        synchronized(logBroadcastBuffer) {
            if (logBroadcastBuffer.isNotEmpty()) {
                val logUpdateIntent = Intent(ACTION_LOG_UPDATE)
                logUpdateIntent.setPackage(application.packageName)
                logUpdateIntent.putStringArrayListExtra(
                    EXTRA_LOG_DATA, ArrayList(logBroadcastBuffer)
                )
                sendBroadcast(logUpdateIntent)
                logBroadcastBuffer.clear()
                Log.d(TAG, "Broadcasted a batch of logs.")
            }
        }
    }

    private fun findAvailablePort(excludedPorts: Set<Int>): Int? {
        (10000..65535)
            .shuffled()
            .forEach { port ->
                if (port in excludedPorts) return@forEach
                runCatching {
                    ServerSocket(port).use { socket ->
                        socket.reuseAddress = true
                    }
                    port
                }.onFailure {
                    Log.d(TAG, "Port $port unavailable: ${it.message}")
                }.onSuccess {
                    return port
                }
            }
        return null
    }

    private lateinit var logFileManager: LogFileManager
    private var logTailJob: Job? = null
    private var tunFd: ParcelFileDescriptor? = null

    @Volatile
    private var reloadingRequested = false
    @Volatile
    private var userStopRequested = false

    override fun onCreate() {
        super.onCreate()
        logFileManager = LogFileManager(this)
        Log.d(TAG, "TProxyService created.")
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        val action = intent.action
        when (action) {
            ACTION_DISCONNECT -> {
                userStopRequested = true
                stopXray()
                return START_NOT_STICKY
            }

            ACTION_RELOAD_CONFIG -> {
                val prefs = Preferences(this)
                if (prefs.disableVpn) {
                    Log.d(TAG, "Received RELOAD_CONFIG action (core-only mode)")
                    reloadingRequested = true
                    XrayNative.stop()
                    serviceScope.launch { runXrayProcess() }
                    return START_STICKY
                }
                if (tunFd == null) {
                    Log.w(TAG, "Cannot reload config, VPN service is not running.")
                    return START_STICKY
                }
                Log.d(TAG, "Received RELOAD_CONFIG action.")
                reloadingRequested = true
                XrayNative.stop()
                serviceScope.launch { runXrayProcess() }
                return START_STICKY
            }

            ACTION_START -> {
                logFileManager.clearLogs()
                val prefs = Preferences(this)
                if (prefs.disableVpn) {
                    serviceScope.launch { runXrayProcess() }
                    val successIntent = Intent(ACTION_START)
                    successIntent.setPackage(application.packageName)
                    sendBroadcast(successIntent)

                    @Suppress("SameParameterValue") val channelName = "nosocks"
                    initNotificationChannel(channelName)
                    createNotification(channelName)

                } else {
                    startXray()
                }
                return START_STICKY
            }

            else -> {
                logFileManager.clearLogs()
                startXray()
                return START_STICKY
            }
        }
    }

    override fun onBind(intent: Intent): IBinder? {
        return super.onBind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(broadcastLogsRunnable)
        broadcastLogsRunnable.run()
        serviceScope.cancel()
        Log.d(TAG, "TProxyService destroyed.")
        exitProcess(0)
    }

    override fun onRevoke() {
        stopXray()
        super.onRevoke()
    }

    private fun startXray() {
        startService()
        serviceScope.launch { runXrayProcess() }
    }

    private fun runXrayProcess() {
        try {
            Log.d(TAG, "Attempting to start xray process.")
            Log.d(TAG, "ABI list: " + Build.SUPPORTED_ABIS.joinToString(","))
            Log.d(TAG, "filesDir: ${filesDir.absolutePath}")
            val prefs = Preferences(applicationContext)
            val selectedConfigPath = prefs.selectedConfigPath ?: return
            if (!File(selectedConfigPath).exists()) {
                Log.e(TAG, "Selected config not found at $selectedConfigPath")
                appendLogLine("Selected config not found at $selectedConfigPath")
                return
            }
            val configContent = File(selectedConfigPath).readText()
            val apiPort = findAvailablePort(extractPortsFromJson(configContent)) ?: return
            prefs.apiPort = apiPort
            Log.d(TAG, "Found and set API port: $apiPort")
            userStopRequested = false

            val injectedConfigContent = try {
                ConfigUtils.injectStatsService(prefs, configContent)
            } catch (e: JSONException) {
                Log.e(TAG, "Failed to parse config JSON", e)
                appendLogLine("Not a valid Xray config (invalid JSON).")
                return
            }
            val currentConfigFile = File(filesDir, "current.json")
            val geoFiles = FileUtils.ensureGeoFiles(this)
            val withGeo = injectGeoPathsIfPresent(injectedConfigContent, geoFiles)
            val logFile = File(filesDir, "xray_stdout.log")
            val withLogs = injectLogPaths(withGeo, logFile)

            val validation = validateXrayConfig(withLogs)
            if (!validation.isValid) {
                Log.e(TAG, "Not a valid Xray config. Missing inbounds/outbounds.")
                appendLogLine("Not a valid Xray config. Missing inbounds/outbounds.")
                return
            }

            currentConfigFile.writeText(withLogs)
            Log.d(TAG, "Using config file: ${currentConfigFile.absolutePath}")
            val sizeBytes = currentConfigFile.length()
            val sha256 = FileUtils.sha256(currentConfigFile)
            Log.d(TAG, "current.json size=$sizeBytes sha256=$sha256")
            Log.d(TAG, "Config snippet (redacted): ${validation.snippet}")
            Log.d(TAG, "Xray version: " + XrayNative.version())

            logFile.parentFile?.mkdirs()
            if (!logFile.exists()) logFile.createNewFile()
            startLogTailer(logFile)

            Log.d(TAG, "XrayNative.start config=${currentConfigFile.absolutePath} assetDir=${filesDir.absolutePath}")
            val started = XrayNative.start(currentConfigFile.absolutePath, filesDir.absolutePath)
            if (!started) {
                Log.e(TAG, "Failed to start Xray via JNI.")
                appendLogLine("Failed to start Xray via JNI.")
                stopXray()
                return
            }
            prefs.connectedAtMs = System.currentTimeMillis()
            reloadingRequested = false
            appendLogLine("Xray started via JNI. Log file: ${logFile.absolutePath}")
        } catch (e: InterruptedIOException) {
            Log.d(TAG, "Xray process reading interrupted.")
        } catch (e: Exception) {
            Log.e(TAG, "Error executing xray", e)
        }
    }

    private fun stopXray() {
        Log.d(TAG, "stopXray called with keepExecutorAlive=" + false)
        serviceScope.coroutineContext.cancelChildren()
        Log.d(TAG, "CoroutineScope children cancelled.")

        stopLogTailer()
        XrayNative.stop()
        Preferences(this).connectedAtMs = 0L

        Log.d(TAG, "Calling stopService (stopping VPN).")
        stopService()
    }

    private fun appendLogLine(line: String) {
        logFileManager.appendLog(line)
        synchronized(logBroadcastBuffer) {
            logBroadcastBuffer.add(line)
            if (!handler.hasCallbacks(broadcastLogsRunnable)) {
                handler.postDelayed(broadcastLogsRunnable, BROADCAST_DELAY_MS)
            }
        }
    }

    private fun validateXrayConfig(configContent: String): ValidationResult {
        return try {
            val json = JSONObject(configContent)
            val inbounds = json.optJSONArray("inbounds") ?: JSONArray()
            val outbounds = json.optJSONArray("outbounds") ?: JSONArray()
            val isValid = inbounds.length() > 0 && outbounds.length() > 0
            Log.d(TAG, "Config keys: inbounds=${inbounds.length()} outbounds=${outbounds.length()}")
            ValidationResult(isValid, redactSnippet(configContent))
        } catch (e: JSONException) {
            Log.e(TAG, "Invalid JSON config", e)
            ValidationResult(false, redactSnippet(configContent))
        }
    }

    private fun injectGeoPathsIfPresent(
        configContent: String,
        geoFiles: FileUtils.GeoFiles
    ): String {
        val usesGeo = configContent.contains("geoip:") || configContent.contains("geosite:")
        val hasRouting = try {
            JSONObject(configContent).has("routing")
        } catch (e: JSONException) {
            false
        }
        if (!usesGeo && !hasRouting) {
            return configContent
        }
        Log.d(TAG, "Config uses geoip/geosite rules, ensuring absolute paths in routing.")
        return try {
            val json = JSONObject(configContent)
            val routing = json.optJSONObject("routing") ?: JSONObject()
            routing.put("geoip", geoFiles.geoip.absolutePath)
            routing.put("geosite", geoFiles.geosite.absolutePath)
            if (!json.has("routing")) {
                json.put("routing", routing)
            }
            json.toString(2)
        } catch (e: JSONException) {
            Log.e(TAG, "Failed to inject geo paths, using original config", e)
            configContent
        }
    }

    private fun redactSnippet(configContent: String): String {
        val compact = configContent.replace("\n", " ").replace("\r", " ").trim()
        val snippet = compact.take(200)
        val redacted = snippet.replace(
            Regex("\"(password|passwd|psk|secret|key|uuid|token)\"\\s*:\\s*\"[^\"]*\""),
            "\"$1\":\"***\""
        )
        return redacted
    }

    private data class ValidationResult(val isValid: Boolean, val snippet: String)

    private fun injectLogPaths(configContent: String, logFile: File): String {
        return try {
            val json = JSONObject(configContent)
            val logObj = json.optJSONObject("log") ?: JSONObject()
            logObj.put("access", logFile.absolutePath)
            logObj.put("error", logFile.absolutePath)
            if (!logObj.has("loglevel")) {
                logObj.put("loglevel", "info")
            }
            json.put("log", logObj)
            json.toString(2)
        } catch (e: JSONException) {
            Log.e(TAG, "Failed to inject log paths", e)
            configContent
        }
    }

    private fun startLogTailer(logFile: File) {
        stopLogTailer()
        logTailJob = serviceScope.launch {
            var offset = 0L
            while (true) {
                try {
                    if (logFile.exists()) {
                        RandomAccessFile(logFile, "r").use { raf ->
                            if (offset > raf.length()) offset = 0L
                            raf.seek(offset)
                            var line: String?
                            while (raf.readLine().also { line = it } != null) {
                                val text = line ?: continue
                                appendLogLine(text)
                            }
                            offset = raf.filePointer
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error tailing xray log", e)
                }
                delay(1000)
            }
        }
    }

    private fun stopLogTailer() {
        logTailJob?.cancel()
        logTailJob = null
    }

    private fun startService() {
        if (tunFd != null) return
        val prefs = Preferences(this)
        val builder = getVpnBuilder(prefs)
        tunFd = builder.establish()
        if (tunFd == null) {
            stopXray()
            return
        }
        val tproxyFile = File(cacheDir, "tproxy.conf")
        try {
            tproxyFile.createNewFile()
            FileOutputStream(tproxyFile, false).use { fos ->
                val tproxyConf = getTproxyConf(prefs)
                fos.write(tproxyConf.toByteArray())
            }
        } catch (e: IOException) {
            Log.e(TAG, e.toString())
            stopXray()
            return
        }
        tunFd?.fd?.let { fd ->
            TProxyStartService(tproxyFile.absolutePath, fd)
        } ?: run {
            Log.e(TAG, "tunFd is null after establish()")
            stopXray()
            return
        }

        val successIntent = Intent(ACTION_START)
        successIntent.setPackage(application.packageName)
        sendBroadcast(successIntent)
        @Suppress("SameParameterValue") val channelName = "socks5"
        initNotificationChannel(channelName)
        createNotification(channelName)
    }

    private fun getVpnBuilder(prefs: Preferences): Builder = Builder().apply {
        setBlocking(false)
        setMtu(prefs.tunnelMtu)

        if (prefs.bypassLan) {
            addRoute("10.0.0.0", 8)
            addRoute("172.16.0.0", 12)
            addRoute("192.168.0.0", 16)
        }
        if (prefs.httpProxyEnabled) {
            setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", prefs.socksPort))
        }
        if (prefs.ipv4) {
            addAddress(prefs.tunnelIpv4Address, prefs.tunnelIpv4Prefix)
            addRoute("0.0.0.0", 0)
            prefs.dnsIpv4.takeIf { it.isNotEmpty() }?.also { addDnsServer(it) }
        }
        if (prefs.ipv6) {
            addAddress(prefs.tunnelIpv6Address, prefs.tunnelIpv6Prefix)
            addRoute("::", 0)
            prefs.dnsIpv6.takeIf { it.isNotEmpty() }?.also { addDnsServer(it) }
        }

        prefs.apps?.forEach { appName ->
            appName?.let { name ->
                try {
                    when {
                        prefs.bypassSelectedApps -> addDisallowedApplication(name)
                        else -> addAllowedApplication(name)
                    }
                } catch (ignored: PackageManager.NameNotFoundException) {
                }
            }
        }
        if (prefs.bypassSelectedApps || prefs.apps.isNullOrEmpty())
            addDisallowedApplication(BuildConfig.APPLICATION_ID)
    }

    private fun stopService() {
        tunFd?.let {
            try {
                it.close()
            } catch (ignored: IOException) {
            } finally {
                tunFd = null
            }
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            TProxyStopService()
        }
        exit()
    }

    @Suppress("SameParameterValue")
    private fun createNotification(channelName: String) {
        val i = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, channelName)
        val notify = notification.setContentTitle(getString(R.string.app_name))
            .setSmallIcon(R.drawable.ic_stat_name).setContentIntent(pi).build()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(1, notify)
        } else {
            startForeground(1, notify, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        }
    }

    private fun exit() {
        val stopIntent = Intent(ACTION_STOP)
        stopIntent.setPackage(application.packageName)
        sendBroadcast(stopIntent)
        stopSelf()
    }

    @Suppress("SameParameterValue")
    private fun initNotificationChannel(channelName: String) {
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val name: CharSequence = getString(R.string.app_name)
        val channel = NotificationChannel(channelName, name, NotificationManager.IMPORTANCE_DEFAULT)
        notificationManager.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_CONNECT: String = "com.simplexray.an.CONNECT"
        const val ACTION_DISCONNECT: String = "com.simplexray.an.DISCONNECT"
        const val ACTION_START: String = "com.simplexray.an.START"
        const val ACTION_STOP: String = "com.simplexray.an.STOP"
        const val ACTION_LOG_UPDATE: String = "com.simplexray.an.LOG_UPDATE"
        const val ACTION_RELOAD_CONFIG: String = "com.simplexray.an.RELOAD_CONFIG"
        const val EXTRA_LOG_DATA: String = "log_data"
        private const val TAG = "VpnService"
        private const val BROADCAST_DELAY_MS: Long = 3000

        init {
            System.loadLibrary("hev-socks5-tunnel")
        }

        @JvmStatic
        @Suppress("FunctionName")
        private external fun TProxyStartService(configPath: String, fd: Int)

        @JvmStatic
        @Suppress("FunctionName")
        private external fun TProxyStopService()

        @JvmStatic
        @Suppress("FunctionName")
        private external fun TProxyGetStats(): LongArray?

        fun getNativeLibraryDir(context: Context?): String? {
            if (context == null) {
                Log.e(TAG, "Context is null")
                return null
            }
            try {
                val applicationInfo = context.applicationInfo
                if (applicationInfo != null) {
                    val nativeLibraryDir = applicationInfo.nativeLibraryDir
                    Log.d(TAG, "Native Library Directory: $nativeLibraryDir")
                    return nativeLibraryDir
                } else {
                    Log.e(TAG, "ApplicationInfo is null")
                    return null
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error getting native library dir", e)
                return null
            }
        }

        private fun getTproxyConf(prefs: Preferences): String {
            var tproxyConf = """misc:
  task-stack-size: ${prefs.taskStackSize}
tunnel:
  mtu: ${prefs.tunnelMtu}
"""
            tproxyConf += """socks5:
  port: ${prefs.socksPort}
  address: '${prefs.socksAddress}'
  udp: '${if (prefs.udpInTcp) "tcp" else "udp"}'
"""
            if (prefs.socksUsername.isNotEmpty() && prefs.socksPassword.isNotEmpty()) {
                tproxyConf += "  username: '" + prefs.socksUsername + "'\n"
                tproxyConf += "  password: '" + prefs.socksPassword + "'\n"
            }
            return tproxyConf
        }
    }
}
