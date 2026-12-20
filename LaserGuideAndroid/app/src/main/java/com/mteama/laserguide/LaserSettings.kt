package com.mteama.laserguide

import android.content.Context
import org.json.JSONObject
import java.io.File

data class LaserSettings(
    var sMin: Int = 170,
    var minArea: Int = 20,
    var aspectMin: Double = 0.45,
    var filterShape: Boolean = true,
    var roiRadius: Int = 330,
    var centerTol: Int = 5,
    var centerX: Int = W / 2,
    var centerY: Int = H / 2,
    var useWhiteCore: Boolean = true,
    var whiteMin: Int = 200,
    var whiteSMax: Int = 60,
    var haloRMin: Int = 6,
    var haloRMax: Int = 40,
    var haloCoverage: Int = 70,
    var enlargeCircle: Boolean = false,
    var lang: String = "en",
    var cameraIdx: Int = 0
) {
    companion object {
        const val W = 960
        const val H = 720
        const val RED_LO_1 = 0.0
        const val RED_HI_1 = 12.0
        const val RED_LO_2 = 168.0
        const val RED_HI_2 = 180.0
        const val V_MIN = 80.0
        // SHA-256("123")
        const val SETTINGS_PASSWORD_HASH =
            "a665a45920422f9d417e4867efdc4fb8a04a1f3fff1fa07e998e86f7f7a27ae3"

        private const val FILE_NAME = "laser_settings.json"

        fun load(context: Context): LaserSettings {
            val s = LaserSettings()
            val file = File(context.filesDir, FILE_NAME)
            if (!file.exists()) return s
            return try {
                val obj = JSONObject(file.readText(Charsets.UTF_8))
                s.sMin = obj.optInt("s_min", s.sMin)
                s.minArea = obj.optInt("min_area", s.minArea)
                s.aspectMin = obj.optDouble("aspect_min", s.aspectMin)
                s.filterShape = obj.optBoolean("filter_shape", s.filterShape)
                s.roiRadius = obj.optInt("roi_radius", s.roiRadius)
                s.centerTol = obj.optInt("center_tol", s.centerTol)
                s.centerX = obj.optInt("center_x", s.centerX)
                s.centerY = obj.optInt("center_y", s.centerY)
                s.useWhiteCore = obj.optBoolean("use_white_core", s.useWhiteCore)
                s.whiteMin = obj.optInt("white_min", s.whiteMin)
                s.whiteSMax = obj.optInt("white_s_max", s.whiteSMax)
                s.haloRMin = obj.optInt("halo_r_min", s.haloRMin)
                s.haloRMax = obj.optInt("halo_r_max", s.haloRMax)
                s.haloCoverage = obj.optInt("halo_coverage", s.haloCoverage)
                s.enlargeCircle = obj.optBoolean("enlarge_circle", s.enlargeCircle)
                val lg = obj.optString("lang", "en")
                s.lang = if (lg == "ar" || lg == "en") lg else "en"
                s.cameraIdx = obj.optInt("camera_idx", 0)
                s
            } catch (_: Exception) {
                s
            }
        }
    }

    fun save(context: Context): Boolean {
        return try {
            val obj = JSONObject().apply {
                put("s_min", sMin)
                put("min_area", minArea)
                put("aspect_min", aspectMin)
                put("filter_shape", filterShape)
                put("roi_radius", roiRadius)
                put("center_tol", centerTol)
                put("center_x", centerX)
                put("center_y", centerY)
                put("use_white_core", useWhiteCore)
                put("white_min", whiteMin)
                put("white_s_max", whiteSMax)
                put("halo_r_min", haloRMin)
                put("halo_r_max", haloRMax)
                put("halo_coverage", haloCoverage)
                put("enlarge_circle", enlargeCircle)
                put("lang", lang)
                put("camera_idx", cameraIdx)
            }
            File(context.filesDir, FILE_NAME).writeText(obj.toString(2), Charsets.UTF_8)
            true
        } catch (_: Exception) {
            false
        }
    }
}
