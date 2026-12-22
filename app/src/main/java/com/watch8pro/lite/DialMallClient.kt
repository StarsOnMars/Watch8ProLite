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
                val arr = data?.optJSONArray
