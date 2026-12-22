package com.watch8pro.lite

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.TreeMap
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection

data class DialItem(
    val id: String,
    val title: String,
    val previewUrl: String,
    val binUrl: String? = null
)

data class DialPage(
    val currentPage: Int,
    val lastPage: Int,
    val total: Int,
    val dials: List<DialItem>
)

object DialMallClient {

    private const val BASE_URL = "https://dial.768.plus/api/"
    private const val APP_ID = "20200604100001"
    private const val APP_SECRET = "20200604100001"
    private const val BUNDLE_ID = "3"
    private const val LANG = "en"
    private const val FORMAT_ID = "2"
    private const val SHAPE = "1"
    private const val FEATURE = "1F"
    private const val BIN_SIZE = "274432"

    @Volatile
    private var authCode: String? = null

    private val wildcard768Verifier = HostnameVerifier { hostname, session ->
        hostname.endsWith(".768.plus") || hostname == "768.plus" ||
            HttpsURLConnection.getDefaultHostnameVerifier().verify(hostname, session)
    }

    suspend fun fetchDials(rid: Int, page: Int = 1, limit: Int = 20): Result<DialPage> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensureAuth()
                val params = mutableMapOf(
                    "rid" to rid.toString(),
                    "format_id" to FORMAT_ID,
                    "shape" to SHAPE,
                    "feature" to FEATURE,
                    "binsize" to BIN_SIZE,
                    "is_payment" to "0",
                    "page" to page.toString(),
                    "limit" to limit.toString()
                )
                val json = signedGet("dial/get_list", params)
                val data = json.optJSONObject("data")
                    ?: throw IllegalStateException("Empty dial list response: $json")
                val arr = data.optJSONArray("data") ?: data.optJSONArray("list")

                val results = mutableListOf<DialItem>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = obj.optString("id").ifEmpty { obj.optString("dial_id") }
                        val title = obj.optString("title", "Dial #$id")
                        val preview = resolveUrl(
                            obj.optString("thumb").ifEmpty {
                                obj.optString("img_url").ifEmpty { obj.optString("preview") }
                            }
                        )
                        val bin = obj.optString("bin_file").takeIf { it.isNotEmpty() }?.let { resolveUrl(it) }
                        if (id.isNotEmpty()) {
                            results.add(DialItem(id = id, title = title, previewUrl = preview, binUrl = bin))
                        }
                    }
                }

                val currentPage = data.optInt("current_page", page)
                val lastPage = data.optInt("last_page", currentPage)
                val total = data.optInt("total", results.size)

                DialPage(
                    currentPage = currentPage,
                    lastPage = lastPage,
                    total = total,
                    dials = results
                )
            }
        }

    suspend fun resolveBinUrl(dial: DialItem, rid: Int = 10): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            ensureAuth()
            dial.binUrl ?: claimAndGetBinUrl(dial.id)
        }
    }

    suspend fun resolveBinUrl(dialId: String, rid: Int = 10): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            ensureAuth()
            claimAndGetBinUrl(dialId)
        }
    }

    suspend fun downloadBin(binUrl: String): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            val rawBytes = httpGetBytes(binUrl)
            val decoded = decodeDialBin(rawBytes)
            WatchBleService.log("MALL: Decoded ${decoded.size}B (raw ${rawBytes.size}B)")
            decoded
        }
    }

    private fun claimAndGetBinUrl(dialId: String): String {
        val orderRes = signedPost(
            "order/create_order_by_now",
            mutableMapOf("dial_id" to dialId, "buy_num" to "1")
        )
        val orderData = orderRes.optJSONObject("data")
        val odId = orderData?.optString("od_id")
            ?.ifEmpty { orderData.optString("id") }
            ?: throw IllegalStateException("Failed to create dial order: $orderRes")

        val detailRes = signedGet(
            "order/get_owner_detail",
            mutableMapOf("od_id" to odId)
        )
        val binFile = detailRes.optJSONObject("data")?.optString("bin_file")
            ?: throw IllegalStateException("No bin_file in owner detail: $detailRes")

        return resolveUrl(binFile)
    }

    private fun ensureAuth() {
        if (!authCode.isNullOrEmpty()) return
        val res = signedPost("user/login_anonymous", mutableMapOf())
        val code = res.optJSONObject("data")?.optString("authcode")
        if (!code.isNullOrEmpty()) {
            authCode = code
        }
    }

    private fun signedGet(endpoint: String, extraParams: MutableMap<String, String>): JSONObject {
        val signed = buildSignedParams(extraParams)
        val query = signed.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val text = httpGetText("$BASE_URL$endpoint?$query")
        return JSONObject(text)
    }

    private fun signedPost(endpoint: String, extraParams: MutableMap<String, String>): JSONObject {
        val signed = buildSignedParams(extraParams)
        val body = signed.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val conn = openConnection("$BASE_URL$endpoint").apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val text = readResponseText(conn)
        return JSONObject(text)
    }

    private fun buildSignedParams(extraParams: MutableMap<String, String>): Map<String, String> {
        val sorted = TreeMap<String, String>()
        sorted["appid"] = APP_ID
        sorted["bundle_id"] = BUNDLE_ID
        sorted["lang"] = LANG
        sorted["nonce"] = (100000..999999).random().toString()
        sorted["timestamp"] = (System.currentTimeMillis() / 1000L).toString()
        authCode?.let { sorted["authcode"] = it }
        sorted.putAll(extraParams)

        val signBase = sorted.entries
            .filter { it.value.isNotEmpty() }
            .joinToString("&") { "${it.key}=${it.value}" } + "&key=$APP_SECRET"

        sorted["sign"] = md5(signBase).uppercase()
        return sorted
    }

    private fun decodeDialBin(rawBytes: ByteArray): ByteArray {
        val rawText = String(rawBytes, Charsets.UTF_8)
        val unscrambled = rawText
            .replace("\r", "")
            .replace("\n", "")
            .replace(md5("ZZ22").lowercase(), "=")
            .replace(md5("Z22Z").lowercase(), "+")
            .replace(md5("XGHJ").lowercase(), "/")
            .trim()

        return runCatching {
            Base64.decode(unscrambled, Base64.DEFAULT)
        }.getOrElse {
            rawBytes
        }
    }

    private fun resolveUrl(path: String): String {
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        return "https://dial.768.plus/${path.trimStart('/')}"
    }

    private fun openConnection(urlStr: String): HttpURLConnection {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        if (conn is HttpsURLConnection) {
            conn.hostnameVerifier = wildcard768Verifier
        }
        return conn
    }

    private fun httpGetText(urlStr: String): String {
        val conn = openConnection(urlStr).apply { requestMethod = "GET" }
        return readResponseText(conn)
    }

    private fun httpGetBytes(urlStr: String): ByteArray {
        val conn = openConnection(urlStr).apply { requestMethod = "GET" }
        return conn.inputStream.use { it.readBytes() }
    }

    private fun readResponseText(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
    }

    private fun md5(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
