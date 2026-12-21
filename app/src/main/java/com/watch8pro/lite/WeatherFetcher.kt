package com.watch8pro.lite

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

data class WeatherSnapshot(
    val city: String,
    val tempC: Int,
    val minC: Int,
    val maxC: Int,
    val hryCode: Int
)

object WeatherFetcher {
    suspend fun fetch(lat: Double, lon: Double, city: String = "Local"): WeatherSnapshot? =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "https://api.open-meteo.com/v1/forecast" +
                    "?latitude=$lat&longitude=$lon" +
                    "&current=temperature_2m,weather_code" +
                    "&daily=temperature_2m_min,temperature_2m_max" +
                    "&timezone=auto&forecast_days=1"

                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val current = json.getJSONObject("current")
                val daily = json.getJSONObject("daily")

                val tempC = current.getDouble("temperature_2m").roundToInt()
                val wmoCode = current.getInt("weather_code")
                val minC = daily.getJSONArray("temperature_2m_min").getDouble(0).roundToInt()
                val maxC = daily.getJSONArray("temperature_2m_max").getDouble(0).roundToInt()

                WeatherSnapshot(
                    city = city,
                    tempC = tempC,
                    minC = minC,
                    maxC = maxC,
                    hryCode = mapWmoToHryCode(wmoCode)
                )
            }.getOrNull()
        }

    /** Maps WMO weather codes to common HryFine icon IDs (0=Sun, 1=Cloudy, 2=Overcast, 3=Rain, 4=Snow). */
    private fun mapWmoToHryCode(wmo: Int): Int = when (wmo) {
        0 -> 0
        1, 2 -> 1
        3, 45, 48 -> 2
        in 51..67, in 80..82, in 95..99 -> 3
        in 71..77, 85, 86 -> 4
        else -> 1
    }
}