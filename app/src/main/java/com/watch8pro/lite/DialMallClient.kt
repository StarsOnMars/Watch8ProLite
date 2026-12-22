package com.watch8pro.lite

import android.util.Base64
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

data class DialPageResult(
    val dials: List<DialItem>,
    val currentPage: Int,
    val lastPage: Int,
    val total: Int
)

object DialMallClient {
    private const val BASE_URL = "https://dial.lhzl666.com/api/"
    private const val SIGN_KEY = "5317efb0d5949ae2144d3c8040cafdbb"
    private const val APP_ID   = "hfa6481b99d"
    private const val FORMAT_ID = "2"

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

    /** Fetches a page of the Dial Mall catalog for your watch's resolution ID (rid). */
    suspend fun fetchDials(rid: Int, page: Int = 1): Result<DialPageResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (authCode.isBlank()) login().getOrThrow()
                val params = mutableMapOf(
                    "rid" to rid.toString(),
                    "format_id" to FORMAT_ID,
                    "shape" to "1",
                    "feature" to "1F",
                    "binsize" to "274432",
                    "is_payment" to "0",
                    "page" to page.toString(),
                    "limit" to "20"
                )
                params["sign"] = sign(params, includeAuth = true)

                val json = getQuery(BASE_URL + "dial/get_list", params)
                val data = json.optJSONObject("data")
                val arr = data?.optJSONArray("data")
                    ?: error(json.optString("msg", "No dials found for rid=$rid"))

                val items = buildList {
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

                DialPageResult(
                    dials = items,
                    currentPage = data.optInt("current_page", page),
                    lastPage = data.optInt("last_page", page).coerceAtLeast(1),
                    total = data.optInt("total", items.size)
                )
            }
        }

    /** Claims a free dial with buy_num=1 and fetches its .bin download URL via od_id. */
    suspend fun resolveBinUrl(dial: DialItem, rid: Int): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (dial.binUrl.isNotBlank()) return@runCatching normalizeUrl(dial.binUrl)

                // 1. Claim the free dial via order/create_order_by_now (buy_num=1 required)
                val orderParams = mutableMapOf(
                    "dial_id" to dial.id,
                    "rid" to rid.toString(),
                    "buy_num" to "1"
                )
                orderParams["sign"] = sign(orderParams, includeAuth = true)
                val orderRes = postForm(BASE_URL + "order/create_order_by_now", orderParams)

                // Check if bin_file is already returned in the order response
                extractBinUrl(orderRes)?.let { return@runCatching normalizeUrl(it) }

                val orderData = orderRes.optJSONObject("data")
                val odId = listOf("od_id", "id", "order_id")
                    .mapNotNull { key ->
                        orderData?.optString(key)?.takeIf { it.isNotBlank() && it != "null" && it != "0" }
                    }
                    .firstOrNull()
                    ?: orderRes.optString("data").takeIf { it.isNotBlank() && !it.startsWith("{") && it != "null" }

                // 2. Query order/get_owner_detail with od_id (= data.id)
                val detailRes = fetchOwnerDetail(dial.id, rid, odId = odId)
                extractBinUrl(detailRes)?.let { return@runCatching normalizeUrl(it) }

                error("No bin_file found. order=$orderRes | detail=$detailRes")
            }
        }

    private fun fetchOwnerDetail(dialId: String, rid: Int, odId: String?): JSONObject {
        val params = mutableMapOf(
            "dial_id" to dialId,
            "rid" to rid.toString()
        )
        if (!odId.isNullOrBlank()) {
            params["od_id"] = odId
        }
        params["sign"] = sign(params, includeAuth = true)
        return getQuery(BASE_URL + "order/get_owner_detail", params)
    }

    private fun extractBinUrl(json: JSONObject): String? {
        val data = json.optJSONObject("data") ?: return null
        return listOf("bin_file", "file_url", "down_url", "bin_url", "url")
            .map { data.optString(it).trim() }
            .firstOrNull { it.isNotBlank() && it != "null" }
    }

    /** Downloads the .bin watch face, unscrambles HryFine's MD5 placeholders, and Base64-decodes it. */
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
                val rawBytes = conn.inputStream.use { it.readBytes() }
                val decoded = if (isLikelyBase64(rawBytes)) {
                    decodeDialBin(rawBytes)
                } else {
                    rawBytes
                }
                WatchBleService.log("MALL: Decoded ${decoded.size}B (raw ${rawBytes.size}B)")
                decoded
            }
        }

    private fun decodeDialBin(rawBytes: ByteArray): ByteArray {
        val unscrambled = String(rawBytes, Charsets.UTF_8)
            .replace("\r", "")
            .replace("\n", "")
            .replace(md5Lower("ZZ22"), "=")
            .replace(md5Lower("Z22Z"), "+")
            .replace(md5Lower("XGHJ"), "/")
            .trim()
        return Base64.decode(unscrambled, Base64.DEFAULT)
    }

    private fun md5Lower(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun isLikelyBase64(bytes: ByteArray): Boolean {
        if (bytes.size < 16) return false
        val sampleLen = minOf(bytes.size, 64)
        for (i in 0 until sampleLen) {
            val c = bytes[i].toInt() and 0xFF
            val ok = (c in 'A'.code..'Z'.code) ||
                (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '+'.code || c == '/'.code || c == '='.code ||
                c == '\n'.code || c == '\r'.code
            if (!ok) return false
        }
        return true
    }

    private fun normalizeUrl(raw: String): String = when {
        raw.startsWith("http://") || raw.startsWith("https://") -> raw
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
