package eu.kanade.tachiyomi.extension.zh.bilinovel

import android.util.Base64
import eu.kanade.tachiyomi.network.awaitSuccess
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.UUID

internal const val API_BASE = "https://api.readpai.com/phone/api/client/bilinovel/"

/**
 * The official app's version code is published nowhere, but version/check — the ungated call
 * that announces the newest name — sorts any code against that name three ways: the live pair
 * answers 200, an older real code answers [MISMATCH_MSG], and never-used codes answer anything
 * else. Never-used codes also sit in gaps between releases (72 and 73 were skipped), which
 * [resolve] settles with a lookahead before trusting them. The shipped pair below is only a
 * latency courtesy: any stale code climbs back in ~2·log2(distance) probes.
 * The shipped pair is the newest at release time; the editable client code overrides it.
 */
private const val DEFAULT_VERSION_CODE = 80
private const val DEFAULT_VERSION_NAME = "1.9.7"
private const val PROBE_LOOKAHEAD = 3
private const val LIMIT_RETRIES = 2
private const val LIMIT_BACKOFF_MS = 30_000L
private const val MISMATCH_MSG = "版本信息不匹配"

private const val VERSION_NAME_FAIL = "获取客户端最新版本号失败"
private const val VERSION_CODE_FAIL = "探测客户端最新版本码失败"
internal const val APP_PACKAGE = "com.linovelib.bilinovel"

internal const val TOKEN = "token"

/** 2.0.0 signs every request that carries a login token with an ECDSA P-256 device
 * proof; the server accepts any key pair that signs correctly, so one generated once and
 * kept answers for every login. */
private const val PREF_DEVICE_KEY = "DEVICE_KEY"
private const val PREF_DEVICE_PUB = "DEVICE_PUB"

/** Shown whenever a call needs a login the client cannot (re-)establish by itself. */
internal const val LOGIN_HINT = "请先在「插件设置」中登录后再试"

/** The same hint for a book the account cannot open without logging in. */
internal const val READ_HINT = "该作品阅读受限，请先在「插件设置」中登录后再试"

private val API_URL = API_BASE.toHttpUrl()
private val JSON = "application/json; charset=utf-8".toMediaType()
private val TEN_YEARS = 10L * 365 * 24 * 60 * 60 * 1000

private fun BiliNovel.apiHeaders(token: String?, version: Pair<Int, String>, url: HttpUrl, bodyBytes: ByteArray) = headers.newBuilder()
    .set("User-Agent", "Bilinovel/${version.second} (Android 14; Pixel 8)")
    .set("App-Version-Code", version.first.toString())
    .set("App-Version-Name", version.second)
    .set("X-App-Package-Name", APP_PACKAGE)
    .set("X-App-Language", "zh-CN")
    .apply {
        deviceProofHeaders(token ?: "", url, bodyBytes, version.first.toString()).forEach { (name, value) -> set(name, value) }
        if (!token.isNullOrEmpty()) set("Authorization", token)
    }
    .build()

private fun BiliNovel.deviceProofHeaders(token: String, url: HttpUrl, bodyBytes: ByteArray, versionCode: String): Map<String, String> {
    val pair = deviceKeyPair()
    val nonce = UUID.randomUUID().toString().replace("-", "")
    val time = (System.currentTimeMillis() / 1000).toString()
    val canonical = buildList {
        add("BN-DEVICE-1")
        add("POST")
        // The official client strips the /phone/api mount prefix from the path it signs.
        add(url.encodedPath.removePrefix("/phone/api").removeSuffix("/"))
        add(sha256hex(url.query ?: ""))
        add(sha256hex(JSON.toString()))
        add(sha256hex(bodyBytes))
        add(sha256hex(token))
        add(sha256hex(pair.public.encoded))
        add(versionCode)
        add(time)
        add(nonce)
    }.joinToString("\n")
    val signature = Signature.getInstance("SHA256withECDSA").apply {
        initSign(pair.private)
        update(canonical.toByteArray(Charsets.UTF_8))
    }.sign()
    // android.util.Base64's URL_SAFE keeps the '=' padding the server omits.
    return mapOf(
        "X-BN-Device-Key" to b64url(pair.public.encoded),
        "X-BN-Nonce" to nonce,
        "X-BN-Time" to time,
        "X-BN-Signature" to b64url(signature),
    )
}

private val deviceKeyLock = Any()

@Volatile
private var deviceKeyPairCache: KeyPair? = null

private fun BiliNovel.deviceKeyPair(): KeyPair {
    deviceKeyPairCache?.let { return it }
    return synchronized(deviceKeyLock) { deviceKeyPairCache ?: loadDeviceKeyPair().also { deviceKeyPairCache = it } }
}

private fun BiliNovel.loadDeviceKeyPair(): KeyPair {
    val storedKey = pref.getString(PREF_DEVICE_KEY, null)
    val storedPub = pref.getString(PREF_DEVICE_PUB, null)
    if (storedKey != null && storedPub != null) {
        runCatching {
            val factory = KeyFactory.getInstance("EC")
            val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(b64decode(storedKey)))
            val publicKey = factory.generatePublic(X509EncodedKeySpec(b64decode(storedPub)))
            if (privateKey.algorithm == "EC" && publicKey.algorithm == "EC") return KeyPair(publicKey, privateKey)
        }
    }
    return newDeviceKeyPair()
}

private fun BiliNovel.newDeviceKeyPair(): KeyPair {
    val generator = KeyPairGenerator.getInstance("EC")
    generator.initialize(ECGenParameterSpec("secp256r1"))
    val pair = generator.generateKeyPair()
    pref.mirror(PREF_DEVICE_KEY, b64url(pair.private.encoded))
    pref.mirror(PREF_DEVICE_PUB, b64url(pair.public.encoded))
    return pair
}

private fun sha256hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }

private fun sha256hex(value: String): String = sha256hex(value.toByteArray(Charsets.UTF_8))

private fun b64url(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP).replace("=", "")

private fun b64decode(value: String): ByteArray = Base64.decode(value, Base64.URL_SAFE or Base64.NO_PADDING)

/**
 * POSTs one client-API call and returns the envelope. A 401 is retried once after a silent
 * re-login; when that is not possible, the reader is told to log in first.
 */
internal suspend fun BiliNovel.apiPost(
    path: String,
    body: JSONObject = JSONObject(),
    query: Map<String, String> = emptyMap(),
    restricted: Boolean = false,
    retryLogin: Boolean = true,
    retryVersion: Boolean = true,
): JSONObject {
    val version = versionPair()
    val url = API_URL.newBuilder()
        .addPathSegments(path)
        .apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }
        .build()
    val bodyBytes = body.toString().toByteArray(Charsets.UTF_8)
    val request = Request.Builder()
        .url(url)
        .headers(apiHeaders(clientToken(), version, url, bodyBytes))
        .post(bodyBytes.toRequestBody(JSON))
        .build()
    val envelope = client.newCall(request).awaitSuccess().use { JSONObject(it.body.string()) }
    return when (val code = envelope.optInt("code")) {
        200 -> envelope
        401 -> {
            if (retryLogin && login() == null) {
                return apiPost(path, body, query, restricted, retryLogin = false)
            }
            // A token that cannot be renewed would only keep the progress switch looking enabled.
            if (clientToken() != null) clearToken()
            refreshLoginSummary()
            throw Exception(if (restricted) READ_HINT else LOGIN_HINT)
        }

        403, 501 -> {
            if (retryVersion) {
                learnVersion()
                return apiPost(path, body, query, restricted, retryLogin, retryVersion = false)
            }
            throw Exception(VERSION_CODE_FAIL)
        }
        else -> throw Exception(envelope.optString("msg").ifBlank { "请求失败（$code）" })
    }
}

/** The stored pair once learned; the shipped defaults until the gate rejects them. */
internal fun BiliNovel.versionPair(): Pair<Int, String> = (pref.getString(PREF_VERSION_CODE, null)?.trim()?.toIntOrNull() ?: DEFAULT_VERSION_CODE) to
    (pref.getString(PREF_VERSION_NAME, DEFAULT_VERSION_NAME) ?: DEFAULT_VERSION_NAME)

/**
 * Called when the gate rejects the current pair: asks the ungated check for the newest name,
 * then finds the code that answers 200 for it. The stale code is only a lower bound when the
 * check still calls it a known, older code; one it calls unknown may sit above the newest one
 * (a manual edit), so the search then starts at the shipped default instead and climbs.
 */
private suspend fun BiliNovel.learnVersion() {
    val stale = versionPair()
    val name = runCatching { announcedVersionName(stale) }.getOrElse { throw Exception(VERSION_NAME_FAIL) }
    val shipped = classify(DEFAULT_VERSION_CODE, name)
    // A stale code paired with the announced name is the newest one outright; only a code the
    // check still calls known is guaranteed at or below it, so it seeds the upward search.
    val staleVerdict = if (stale.first == DEFAULT_VERSION_CODE) shipped else classify(stale.first, name)
    val code = when {
        shipped == Verdict.CURRENT -> DEFAULT_VERSION_CODE
        staleVerdict == Verdict.CURRENT -> stale.first
        staleVerdict == Verdict.KNOWN -> findCurrentCode(stale.first, name)
        else -> findCurrentCode(DEFAULT_VERSION_CODE, name)
    } ?: throw Exception(VERSION_CODE_FAIL)
    pref.mirror(PREF_VERSION_CODE, code.toString())
    pref.mirror(PREF_VERSION_NAME, name)
}

/** The update check is not version-gated: even a rejected pair may ask for the newest name. */
private suspend fun BiliNovel.announcedVersionName(version: Pair<Int, String>): String {
    val envelope = versionPost("version/check", version).takeIf { it.optInt("code") == 200 }
        ?: versionPost("version/check", DEFAULT_VERSION_CODE to DEFAULT_VERSION_NAME)
    if (envelope.optInt("code") != 200) throw Exception(envelope.optString("msg"))
    return envelope.data().str("versionName")
}

/** What version/check says about one code paired with the announced name. */
private enum class Verdict { KNOWN, CURRENT, UNKNOWN }

/**
 * The check verdict for one code. Source throttling (measured: ~10 calls pass, then 429, still
 * throttled 30 s later and fine ~60 s later) is retried with backoff and never mistaken for
 * UNKNOWN, which would bound the search below the real top.
 */
private suspend fun BiliNovel.classify(code: Int, name: String): Verdict {
    var retries = 0
    while (true) {
        val envelope = versionPost("version/check", code to name)
        when (val verdict = envelope.optInt("code")) {
            200 -> return Verdict.CURRENT
            429 -> if (retries++ >= LIMIT_RETRIES) {
                throw Exception("源站请求过于频繁，请稍后再试")
            } else {
                delay(LIMIT_BACKOFF_MS)
            }
            else -> return if (envelope.optString("msg") == MISMATCH_MSG) Verdict.KNOWN else Verdict.UNKNOWN
        }
    }
}

/**
 * One probe round: classifies [code] together with the next [PROBE_LOOKAHEAD] codes concurrently.
 * A CURRENT result returns at once and cancels its siblings; otherwise the highest KNOWN code
 * stands in, and a window with neither proves the top has been passed. The search never stores a
 * pair a 200 has not proven, so a gap run longer than the lookahead costs a rerun on the next
 * rejected request, not a bad pair.
 */
private suspend fun BiliNovel.resolve(code: Int, name: String): Pair<Verdict, Int> = coroutineScope {
    val results = Channel<Pair<Verdict, Int>>(Channel.UNLIMITED)
    (code..code + PROBE_LOOKAHEAD).forEach { probe -> launch { results.trySend(classify(probe, name) to probe) } }
    var known: Pair<Verdict, Int>? = null
    repeat(PROBE_LOOKAHEAD + 1) {
        val result = results.receive()
        if (result.first == Verdict.CURRENT) {
            return@coroutineScope result
        }
        if (result.first == Verdict.KNOWN) {
            val prev = known
            if (prev == null || result.second > prev.second) known = result
        }
    }
    val outcome = known ?: (Verdict.UNKNOWN to code)
    outcome
}

/** Doubling to bound the top, then binary search for the live pair; null when never proven. */
private suspend fun BiliNovel.findCurrentCode(stale: Int, name: String): Int? {
    var lo = stale
    var step = 1
    var hi = -1
    while (hi < 0) {
        val (verdict, at) = resolve(lo + step, name)
        when (verdict) {
            Verdict.CURRENT -> return at
            Verdict.KNOWN -> lo = at.also { step *= 2 }
            Verdict.UNKNOWN -> hi = at
        }
    }
    while (lo + 1 < hi) {
        val (verdict, at) = resolve((lo + hi) / 2, name)
        when (verdict) {
            Verdict.CURRENT -> return at
            Verdict.KNOWN -> lo = at
            Verdict.UNKNOWN -> hi = at
        }
    }
    return null
}

private suspend fun BiliNovel.versionPost(path: String, version: Pair<Int, String>): JSONObject {
    val url = (API_BASE + path).toHttpUrl()
    val request = Request.Builder()
        .url(API_BASE + path)
        .headers(apiHeaders(null, version, url, "{}".toByteArray(Charsets.UTF_8)))
        .post("{}".toRequestBody(JSON))
        .build()
    val envelope = probeClient.newCall(request).awaitSuccess().use { JSONObject(it.body.string()) }
    return envelope
}

internal fun JSONObject.data(): JSONObject = optJSONObject("data") ?: throw Exception("服务端未返回数据")

internal fun JSONObject.dataArray(): JSONArray = optJSONArray("data") ?: throw Exception("服务端未返回数据")

internal fun JSONObject.str(key: String) = optString(key)

internal fun JSONObject.int(key: String) = optInt(key)

internal fun JSONObject.arr(key: String) = optJSONArray(key)

internal fun JSONArray.objects() = List(length()) { getJSONObject(it) }

/** The session token lives in the same cookie jar the web view writes to. */
internal fun BiliNovel.clientToken(): String? = client.cookieJar.loadForRequest(API_URL).firstOrNull { it.name == TOKEN && it.value.isNotEmpty() }?.value

internal fun BiliNovel.saveToken(value: String) {
    client.cookieJar.saveFromResponse(
        API_URL,
        listOf(
            Cookie.Builder()
                .domain(API_URL.host)
                .path("/")
                .name(TOKEN)
                .value(value)
                .secure()
                // No expiry logic anywhere: the far date is only how the cookie store keeps it.
                .expiresAt(System.currentTimeMillis() + TEN_YEARS)
                .build(),
        ),
    )
}

internal fun BiliNovel.clearToken() {
    client.cookieJar.saveFromResponse(
        API_URL,
        listOf(Cookie.Builder().domain(API_URL.host).path("/").name(TOKEN).value("").expiresAt(0).build()),
    )
}

/** Logs in with the credentials from the settings; null on success, the reason otherwise. */
internal suspend fun BiliNovel.login(): String? = runCatching {
    val user = pref.getString(PREF_ACCOUNT, null)?.trim()?.takeIf(String::isNotEmpty) ?: return "未填写账号密码"
    val pass = pref.getString(PREF_PASSWORD, null)?.takeIf(String::isNotEmpty) ?: return "未填写账号密码"

    val challenge = apiPost(
        "user/login/challenge",
        JSONObject().put("uname", user).put("pass", pass),
        retryLogin = false,
    ).data()

    val nonce = UUID.randomUUID().toString().replace("-", "")
    val timestamp = System.currentTimeMillis()
    val proof = listOf(challenge.str("challenge"), user, pass, nonce, timestamp.toString())
        .joinToString("|")
        .md5()

    val token = apiPost(
        "user/login",
        JSONObject()
            .put("uname", user)
            .put("pass", pass)
            .put("challengeId", challenge.str("challengeId"))
            .put("proof", proof)
            .put("nonce", nonce)
            .put("timestamp", timestamp),
        retryLogin = false,
    ).data().str("token")

    saveToken(token)
    loginError = null
    null
}.getOrElse { t ->
    loginError = t.message?.takeIf(String::isNotBlank) ?: "网络或服务异常"
    loginError
}

private fun String.md5(): String = MessageDigest.getInstance("MD5").digest(toByteArray()).joinToString("") { "%02x".format(it) }
