package com.watch8pro.lite

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.TreeMap
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

data class DialItem(
    val id: String,
    val title: String,
    val binUrl: String,
    val previewUrl: String
)

object DialMallClient {
    private const val BASE_URL = "https://dial.lhzl666.com/api/"
    private const val SIGN_KEY = "5317efb0d5949ae2144d3c8040cafdbb"
    private const val APP_ID   = "hfa6481b99d"

    @Volatile
    var authCode: String = ""

    /** Matches Constans.getPubQueryMap() + SignUtils.getSign() + StringUtils.md5Encode32() (UPPERCASE). */
    private fun sign(params: MutableMap<String, String>, includeAuth: Boolean): String {
        params["appid"] = APP_ID
        params["bundle_id"] = "3"
        params["lang"] = "en"
        params["nonce"] = (100000..999999).random().toString()
        params["timestamp"] = (System.currentTimeMillis() / 1000L).toString()
        if (includeAuth && authCode.isNotEmpty()) {
            params["authcode"] = authCode
        }
        val sorted = TreeMap(params)
        val sb = StringBuilder()
        for ((k, v) in sorted) {
            if (v.isNotEmpty() && v != "0") {
                sb.append(k).append("=").append(v).append("&")
            }
        }
        sb.append("key=").append(SIGN_KEY)
        val digest = MessageDigest.getInstance("MD5").digest(sb.toString().toByteArray())
        return digest.joinToString("") { "%02X".format(it) }
    }

    /** Logs in with an existing HryFine email/password, or anonymously if email is blank. */
    suspend fun login(email: String = "", password: String = ""): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val params = mutableMapOf<String, String>()
                val endpoint = if (email.isNotBlank() && password.isNotBlank()) {
                    params["email"] = email
                    params["password"] = password
                    "login_account/login"
                } else {
                    params["uuid"] = UUID.randomUUID().toString().replace("-", "")
                    params["pid"] = ""
                    "login_anonymous/login"
                }
                params["sign"] = sign(params, includeAuth = false)

                val json = postForm(BASE_URL + endpoint, params)
                val data = json.optJSONObject("data")
                    ?: error(json.optString("msg", "Login failed"))
                val code = data.optString("authcode")
                if (code.isBlank()) error("No authcode returned")
                authCode = code
                code
            }
        }

    /** Fetches the Dial Mall catalog for your watch's resolution ID (rid). */
    suspend fun fetchDials(rid: Int, page: Int = 1): Result<List<DialItem>> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (authCode.isBlank()) login().getOrThrow()
                val params = mutableMapOf(
                    "rid" to rid.toString(),
                    "page" to page.toString(),
                    "limit" to "20"
                )
                params["sign"] = sign(params, includeAuth = true)

                val json = getQuery(BASE_URL + "dial/get_list", params)
                val data = json.optJSONObject("data")
                val arr = data?.optJSONArray("data")
                    ?: error(json.optString("msg", "No dials found for rid=$rid"))

                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        val id = obj.optString("id")
                        val name = obj.optString("alias_en").ifBlank {
                            obj.optString("title", "Dial #$id")
                        }
                        val rawPreview = obj.optString("preview").ifBlank { obj.optString("thumb") }
                        val preview = normalizeUrl(rawPreview)
                        if (id.isNotBlank()) {
                            add(DialItem(id = id, title = name, binUrl = "", previewUrl = preview))
                        }
                    }
                }
            }
        }

    /** Claims a free dial if needed and fetches its .bin download URL from order/get_owner_detail. */
    suspend fun resolveBinUrl(dial: DialItem, rid: Int): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (dial.binUrl.startsWith("http")) return@runCatching normalizeUrl(dial.binUrl)

                fetchOwnerBinUrl(dial.id, rid)?.let { return@runCatching normalizeUrl(it) }

                val orderParams = mutableMapOf(
                    "dial_id" to dial.id,
                    "rid" to rid.toString()
                )
                orderParams["sign"] = sign(orderParams, includeAuth = true)
                postForm(BASE_URL + "order/create_order_by_now", orderParams)

                fetchOwnerBinUrl(dial.id, rid)?.let { normalizeUrl(it) }
                    ?: error("Could not find .bin URL in owner detail response")
            }
        }

    private fun fetchOwnerBinUrl(dialId: String, rid: Int): String? {
        val params = mutableMapOf(
            "dial_id" to dialId,
            "rid" to rid.toString()
        )
        params["sign"] = sign(params, includeAuth = true)
        val json = getQuery(BASE_URL + "order/get_owner_detail", params)
        val data = json.optJSONObject("data") ?: return null
        return listOf("bin_file", "file_url", "down_url", "bin_url", "url")
            .map { data.optString(it) }
            .firstOrNull { it.startsWith("http") }
    }

    /** Downloads the raw .bin watch face bytes. */
    suspend fun downloadBin(url: String): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            runCatching {
                val safeUrl = normalizeUrl(url)
                val conn = (URL(safeUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                    if (this is HttpsURLConnection) {
                        setHostnameVerifier { hostname, session ->
                            hostname.endsWith("768.plus", ignoreCase = true) ||
                                HttpsURLConnection.getDefaultHostnameVerifier().verify(hostname, session)
                        }
                    }
                }
                conn.inputStream.use { it.readBytes() }
            }
        }

    private fun normalizeUrl(raw: String): String = when {
        raw.startsWith("http://") -> raw.replaceFirst("http://", "https://")
        raw.startsWith("https://") -> raw
        raw.startsWith("/") -> "https://dial.lhzl666.com$raw"
        raw.isNotBlank() -> "https://dial.lhzl666.com/$raw"
        else -> ""
    }

    private fun getQuery(url: String, params: Map<String, String>): JSONObject {
        val qs = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val conn = (URL("$url?$qs").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 15000
        }
        return JSONObject(conn.inputStream.bufferedReader().readText())
    }

    private fun postForm(url: String, params: Map<String, String>): JSONObject {
        val body = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connectTimeout = 15000
            readTimeout = 15000
        }
        conn.outputStream.use { it.write(body.toByteArray()) }
        return JSONObject(conn.inputStream.bufferedReader().readText())
    }
}
