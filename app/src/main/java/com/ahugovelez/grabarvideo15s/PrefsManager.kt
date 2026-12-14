package com.ahugovelez.grabarvideo15s

import android.content.Context

object PrefsManager {
    private const val PREFS_NAME = "grabar_video_15s_prefs"

    fun getWidth(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("width", 1280)

    fun getHeight(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("height", 720)

    fun getFps(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("fps", 15)

    fun getIso(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString("iso", "auto") ?: "auto"

    fun isManualIsoEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("manual_iso_enabled", false)

    fun getManualIsoValue(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("manual_iso_value", 400)

    // Tiempo de exposición manual en milisegundos (ms) -> se convierte a ns para Camera2
    fun isManualExposureEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("manual_exposure_enabled", false)

    fun getManualExposureMs(context: Context): Float =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getFloat("manual_exposure_ms", 16.0f)

    // Duración mínima de fotograma en milisegundos (ms) -> se convierte a ns para Camera2
    fun isManualFrameDurationEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("manual_frame_duration_enabled", false)

    fun getManualFrameDurationMs(context: Context): Float =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getFloat("manual_frame_duration_ms", 66.7f)

    fun getExposureStep(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("exposure_step", 0)

    fun getQualityPercent(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("quality_percent", 50)

    fun isServiceEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("service_enabled", true)

    fun setServiceEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean("service_enabled", enabled).apply()
    }

    fun saveSettings(
        context: Context,
        width: Int,
        height: Int,
        fps: Int,
        iso: String,
        exposureStep: Int,
        qualityPercent: Int,
        manualIsoEnabled: Boolean,
        manualIsoValue: Int,
        manualExposureEnabled: Boolean,
        manualExposureMs: Float,
        manualFrameDurationEnabled: Boolean,
        manualFrameDurationMs: Float
    ) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt("width", width)
            .putInt("height", height)
            .putInt("fps", fps)
            .putString("iso", iso)
            .putInt("exposure_step", exposureStep)
            .putInt("quality_percent", qualityPercent)
            .putBoolean("manual_iso_enabled", manualIsoEnabled)
            .putInt("manual_iso_value", manualIsoValue)
            .putBoolean("manual_exposure_enabled", manualExposureEnabled)
            .putFloat("manual_exposure_ms", manualExposureMs)
            .putBoolean("manual_frame_duration_enabled", manualFrameDurationEnabled)
            .putFloat("manual_frame_duration_ms", manualFrameDurationMs)
            .apply()
    }

    /**
     * Calculo de bitrate optimizado para videos de 15s (~2.2 Mbps en calidad 50% -> ~4.2 MB por 15s,
     * manteniendo buena nitidez en 720p a 15 FPS y quedando por debajo de 5 MB).
     */
    fun computeSafeVideoBitrate(qualityPercent: Int): Int {
        val minBitrate = 900_000     // 0.9 Mbps (~1.7 MB en 15s)
        val maxBitrate = 4_200_000   // 4.2 Mbps (~7.8 MB en 15s máx absoluto)
        val clamped = qualityPercent.coerceIn(1, 100)
        return minBitrate + ((maxBitrate - minBitrate) * (clamped / 100.0)).toInt()
    }
}
