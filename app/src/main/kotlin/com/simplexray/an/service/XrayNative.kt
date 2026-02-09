package com.simplexray.an.service

import android.util.Log

object XrayNative {
    private const val TAG = "XrayNative"
    // adb logcat "VpnService|XrayNative|AndroidRuntime"
    // adb shell run-as com.simplexray.an ls -la files/current.json files/geoip.dat files/geosite.dat

    init {
        try {
            System.loadLibrary("xrayjni")
            Log.d(TAG, "Loaded xrayjni")
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "Failed to load xrayjni", e)
        }
    }

    fun start(configPath: String, assetDir: String): Boolean {
        return try {
            nativeStart(configPath, assetDir)
        } catch (e: Throwable) {
            Log.e(TAG, "nativeStart failed", e)
            false
        }
    }

    fun stop() {
        try {
            nativeStop()
        } catch (e: Throwable) {
            Log.e(TAG, "nativeStop failed", e)
        }
    }

    fun version(): String {
        return try {
            nativeVersion()
        } catch (e: Throwable) {
            Log.e(TAG, "nativeVersion failed", e)
            "unknown"
        }
    }

    private external fun nativeStart(configPath: String, assetDir: String): Boolean
    private external fun nativeStop()
    private external fun nativeVersion(): String
}
