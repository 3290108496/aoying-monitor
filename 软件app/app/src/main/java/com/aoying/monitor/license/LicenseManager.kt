package com.aoying.monitor.license

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaDrm
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import com.aoying.monitor.BuildConfig
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

object LicenseManager {

    private const val PREF_NAME = "ganxi_license_store"
    private const val KEY_LICENSE_CODE = "saved_license_code"
    private const val KEY_LAST_NET_SEC = "last_verified_net_sec"
    private const val CODE_PREFIX = "GX1"
    private const val BACKUP_FILE_NAME = ".ganxi_license_v1.dat"
    private val WIDEVINE_UUID = UUID(-0x121074568629b532L, -0x5c37d8232ae2de13L)

    // Admin ECDSA P-256 Public Key (X.509 Base64URL, fingerprint #B2B9CAE386C7)
    private const val PUBLIC_KEY_B64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEPwLbOBwh5oMTcnA7JyX2MdE9gg_1V5ULqBc80MFzkhcN-aXtWvuLXKE90bBrr6inqL-Fp57he5FG_9lCYznyUw"

    sealed class LicenseState {
        object Checking : LicenseState()
        data class Unactivated(val deviceId: String) : LicenseState()
        data class NetworkError(val deviceId: String, val reason: String) : LicenseState()
        data class Expired(val deviceId: String, val expireAtSec: Long, val planTag: String) : LicenseState()
        data class Tampered(val reason: String) : LicenseState()
        data class Valid(
            val deviceId: String,
            val expireAtSec: Long,
            val issuedAtSec: Long,
            val planTag: String,
            val verifiedNowSec: Long
        ) : LicenseState() {
            val isPermanent: Boolean get() = expireAtSec <= 0L
            fun remainingDays(): Long {
                if (isPermanent) return Long.MAX_VALUE
                val diff = (expireAtSec - verifiedNowSec).coerceAtLeast(0L)
                return (diff + 86399L) / 86400L
            }
            fun remainingHours(): Long {
                if (isPermanent) return Long.MAX_VALUE
                return ((expireAtSec - verifiedNowSec).coerceAtLeast(0L)) / 3600L
            }
        }
    }

    data class ParsedLicense(
        val code: String,
        val deviceId: String,
        val expireAtSec: Long,
        val issuedAtSec: Long,
        val planTag: String
    )

    data class ActivationResult(
        val ok: Boolean,
        val message: String,
        val state: LicenseState? = null
    )

    private val _state = MutableStateFlow<LicenseState>(LicenseState.Checking)
    val state: StateFlow<LicenseState> = _state.asStateFlow()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    /**
     * Generates a hardware-stable device ID ("GX-XXXX-XXXX-XX") that remains identical across
     * uninstall/reinstall and even different APK signing certificates (Widevine DRM ID primary,
     * ANDROID_ID fallback for devices without Widevine).
     */
    @SuppressLint("HardwareIds")
    fun getDeviceId(context: Context): String {
        val appCtx = context.applicationContext
        val hwId = readWidevineHardwareId()
        val stableCore = if (!hwId.isNullOrBlank()) {
            "wdv:$hwId"
        } else {
            val androidId = runCatching {
                Settings.Secure.getString(appCtx.contentResolver, Settings.Secure.ANDROID_ID)
            }.getOrNull().orEmpty()
            "aid:$androidId"
        }
        val seed = "$stableCore|${Build.BRAND}|${Build.MODEL}|ganxi_v1"
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        val hex10 = digest.take(5).joinToString("") { "%02X".format(it) }
        return "GX-${hex10.substring(0, 4)}-${hex10.substring(4, 8)}-${hex10.substring(8, 10)}"
    }

    private fun readWidevineHardwareId(): String? {
        var drm: MediaDrm? = null
        return try {
            drm = MediaDrm(WIDEVINE_UUID)
            val bytes = drm.getPropertyByteArray(MediaDrm.PROPERTY_DEVICE_UNIQUE_ID)
            if (bytes.isNotEmpty()) {
                MessageDigest.getInstance("SHA-256")
                    .digest(bytes)
                    .joinToString("") { "%02x".format(it) }
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    drm?.close()
                } else {
                    @Suppress("DEPRECATION")
                    drm?.release()
                }
            }
        }
    }

    /**
     * Saves a hidden mirror copy of the signed license code (bound strictly to this deviceId)
     * in MediaStore.Downloads so uninstall + reinstall restores activation automatically without re-entering.
     */
    private fun backupLicenseCodeToDownloads(context: Context, code: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val resolver = context.contentResolver
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            // Remove any prior copy owned by this app
            resolver.delete(
                collection,
                "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                arrayOf(BACKUP_FILE_NAME)
            )
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, BACKUP_FILE_NAME)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: return
            resolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(code.toByteArray(Charsets.UTF_8))
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
    }

    private fun restoreLicenseCodeFromDownloads(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val resolver = context.contentResolver
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val projection = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME)
            resolver.query(
                collection,
                projection,
                "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                arrayOf(BACKUP_FILE_NAME),
                "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val id = cursor.getLong(0)
                val uri = android.content.ContentUris.withAppendedId(collection, id)
                val raw = resolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                extractLicenseCode(raw)
            }
        }.getOrNull()
    }

    fun isCurrentlyValid(): Boolean = _state.value is LicenseState.Valid

    fun formatDateTime(epochSec: Long): String {
        if (epochSec <= 0L) return "永久有效"
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
        return fmt.format(Date(epochSec * 1000L))
    }

    fun extractLicenseCode(rawInput: String): String? {
        val match = Regex("GX1\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+").find(rawInput.trim())
        return match?.value
    }

    /**
     * Checks APK signing certificate SHA-256 when EXPECTED_CERT_SHA256 is injected at release build time.
     */
    @Suppress("DEPRECATION")
    private fun verifyApkSignature(context: Context): Boolean {
        val expected = BuildConfig.EXPECTED_CERT_SHA256.trim().uppercase(Locale.US).replace(":", "")
        if (expected.isEmpty()) return true
        return runCatching {
            val pm = context.packageManager
            val sigBytes: ByteArray = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                val signers = info.signingInfo?.apkContentsSigners
                if (signers.isNullOrEmpty()) return false
                signers[0].toByteArray()
            } else {
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                val sigs = info.signatures
                if (sigs.isNullOrEmpty()) return false
                sigs[0].toByteArray()
            }
            val sha256 = MessageDigest.getInstance("SHA-256")
                .digest(sigBytes)
                .joinToString("") { "%02X".format(it) }
            sha256 == expected
        }.getOrDefault(false)
    }

    private fun parseAndVerifyLocal(rawCode: String): ParsedLicense? {
        val code = extractLicenseCode(rawCode) ?: return null
        val parts = code.split(".")
        if (parts.size != 3 || parts[0] != CODE_PREFIX) return null
        return runCatching {
            val payloadBytes = b64Decode(parts[1])
            val sigBytes = b64Decode(parts[2])

            val kf = KeyFactory.getInstance("EC")
            val pub = kf.generatePublic(X509EncodedKeySpec(b64Decode(PUBLIC_KEY_B64)))
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(pub)
            verifier.update(payloadBytes)
            if (!verifier.verify(sigBytes)) return null

            val fields = String(payloadBytes, Charsets.UTF_8).split("|")
            if (fields.size < 5 || fields[0] != "v1") return null
            val deviceId = fields[1]
            val expireAtSec = fields[2].toLongOrNull() ?: return null
            val issuedAtSec = fields[3].toLongOrNull() ?: return null
            val planTag = fields[4]
            ParsedLicense(code, deviceId, expireAtSec, issuedAtSec, planTag)
        }.getOrNull()
    }

    /**
     * Full online verification.
     * - Cold start (isBackgroundRecheck = false): requires live authoritative time.
     * - 24h runtime recheck (isBackgroundRecheck = true): if network is temporarily unavailable while already valid,
     *   do nothing and keep running; only lock when authoritative time confirms expiry.
     */
    suspend fun verifyOnline(context: Context, isBackgroundRecheck: Boolean = false): LicenseState =
        withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            if (!verifyApkSignature(appCtx)) {
                val tampered = LicenseState.Tampered("检测到安装包签名被篡改，已禁止运行")
                _state.value = tampered
                return@withContext tampered
            }

            val deviceId = getDeviceId(appCtx)
            val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            var savedCode = prefs.getString(KEY_LICENSE_CODE, null)

            // Auto-restore after uninstall/reinstall from device-bound MediaStore backup
            if (savedCode.isNullOrBlank()) {
                val restored = restoreLicenseCodeFromDownloads(appCtx)
                if (!restored.isNullOrBlank()) {
                    val checkParsed = parseAndVerifyLocal(restored)
                    if (checkParsed != null && checkParsed.deviceId.equals(deviceId, ignoreCase = true)) {
                        savedCode = checkParsed.code
                        prefs.edit().putString(KEY_LICENSE_CODE, savedCode).apply()
                    }
                }
            }

            if (savedCode.isNullOrBlank()) {
                val st = LicenseState.Unactivated(deviceId)
                _state.value = st
                return@withContext st
            }

            val parsed = parseAndVerifyLocal(savedCode)
            if (parsed == null || !parsed.deviceId.equals(deviceId, ignoreCase = true)) {
                val st = LicenseState.Unactivated(deviceId)
                _state.value = st
                return@withContext st
            }

            if (!isBackgroundRecheck) {
                _state.value = LicenseState.Checking
            }

            val rawNetSec = fetchAuthoritativeEpochSec()
            if (rawNetSec == null) {
                if (isBackgroundRecheck && _state.value is LicenseState.Valid) {
                    return@withContext _state.value
                }
                val err = LicenseState.NetworkError(deviceId, "无法连接权威时间服务器，请保持联网后点击重试")
                _state.value = err
                return@withContext err
            }

            val lastSeen = prefs.getLong(KEY_LAST_NET_SEC, 0L)
            val authoritativeNow = maxOf(rawNetSec, lastSeen)
            if (authoritativeNow > lastSeen) {
                prefs.edit().putLong(KEY_LAST_NET_SEC, authoritativeNow).apply()
            }

            val finalState = if (parsed.expireAtSec > 0L && authoritativeNow >= parsed.expireAtSec) {
                LicenseState.Expired(deviceId, parsed.expireAtSec, parsed.planTag)
            } else {
                LicenseState.Valid(
                    deviceId = deviceId,
                    expireAtSec = parsed.expireAtSec,
                    issuedAtSec = parsed.issuedAtSec,
                    planTag = parsed.planTag,
                    verifiedNowSec = authoritativeNow
                )
            }
            _state.value = finalState
            finalState
        }

    /**
     * Validates a newly pasted license code (signature + device match + live network time) and saves it.
     */
    suspend fun activate(context: Context, rawInput: String): ActivationResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        if (!verifyApkSignature(appCtx)) {
            val tampered = LicenseState.Tampered("检测到安装包签名被篡改，无法激活")
            _state.value = tampered
            return@withContext ActivationResult(false, tampered.reason, tampered)
        }

        val deviceId = getDeviceId(appCtx)
        val extracted = extractLicenseCode(rawInput)
            ?: return@withContext ActivationResult(false, "未识别到有效激活码（应以 GX1. 开头）")

        val parsed = parseAndVerifyLocal(extracted)
            ?: return@withContext ActivationResult(false, "激活码签名校验失败，请确认复制完整且由本软件算号器签发")

        if (!parsed.deviceId.equals(deviceId, ignoreCase = true)) {
            return@withContext ActivationResult(
                false,
                "设备码不匹配：该激活码绑定设备 ${parsed.deviceId}，本机为 $deviceId"
            )
        }

        val rawNetSec = fetchAuthoritativeEpochSec()
            ?: return@withContext ActivationResult(false, "联网校时失败，请检查网络连接后再激活")

        val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val lastSeen = prefs.getLong(KEY_LAST_NET_SEC, 0L)
        val authoritativeNow = maxOf(rawNetSec, lastSeen)

        if (parsed.expireAtSec > 0L && authoritativeNow >= parsed.expireAtSec) {
            return@withContext ActivationResult(
                false,
                "该激活码已于 ${formatDateTime(parsed.expireAtSec)} 过期，请联系管理员重新发码"
            )
        }

        prefs.edit()
            .putString(KEY_LICENSE_CODE, parsed.code)
            .putLong(KEY_LAST_NET_SEC, authoritativeNow)
            .apply()
        backupLicenseCodeToDownloads(appCtx, parsed.code)

        val valid = LicenseState.Valid(
            deviceId = deviceId,
            expireAtSec = parsed.expireAtSec,
            issuedAtSec = parsed.issuedAtSec,
            planTag = parsed.planTag,
            verifiedNowSec = authoritativeNow
        )
        _state.value = valid
        val expireDesc = formatDateTime(parsed.expireAtSec)
        ActivationResult(true, "激活成功！有效期至：$expireDesc", valid)
    }

    private fun fetchAuthoritativeEpochSec(): Long? {
        return fetchBinanceTimeSec()
            ?: fetchOkxTimeSec()
            ?: fetchHttpDateSec("https://www.baidu.com")
            ?: fetchHttpDateSec("https://www.cloudflare.com")
    }

    private fun fetchBinanceTimeSec(): Long? = runCatching {
        val req = Request.Builder().url("https://fapi.binance.com/fapi/v1/time").get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val ms = JsonParser.parseString(resp.body?.string().orEmpty())
                .asJsonObject.get("serverTime")?.asLong ?: return null
            if (ms > 1_700_000_000_000L) ms / 1000L else null
        }
    }.getOrNull()

    private fun fetchOkxTimeSec(): Long? = runCatching {
        val req = Request.Builder().url("https://www.okx.com/api/v5/public/time").get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val data = JsonParser.parseString(resp.body?.string().orEmpty())
                .asJsonObject.getAsJsonArray("data") ?: return null
            if (data.size() == 0) return null
            val ms = data[0].asJsonObject.get("ts")?.asString?.toLongOrNull() ?: return null
            if (ms > 1_700_000_000_000L) ms / 1000L else null
        }
    }.getOrNull()

    private fun fetchHttpDateSec(url: String): Long? = runCatching {
        val req = Request.Builder().url(url).head().build()
        httpClient.newCall(req).execute().use { resp ->
            val dateHeader = resp.header("Date") ?: return null
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
            val parsed = fmt.parse(dateHeader)?.time ?: return null
            if (parsed > 1_700_000_000_000L) parsed / 1000L else null
        }
    }.getOrNull()

    private fun b64Decode(s: String): ByteArray {
        return Base64.decode(s, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }
}
