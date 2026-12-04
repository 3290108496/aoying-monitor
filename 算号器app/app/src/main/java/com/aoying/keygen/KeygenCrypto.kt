package com.aoying.keygen

import android.util.Base64
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

object KeygenCrypto {

    const val CODE_PREFIX = "GX1"
    const val BACKUP_PREFIX = "GXKEY1"

    data class KeyPairBundle(
        val privateKeyB64: String,
        val publicKeyB64: String,
        val fingerprint: String
    )

    data class SignedLicense(
        val code: String,
        val deviceId: String,
        val issuedAtSec: Long,
        val expireAtSec: Long,
        val planTag: String
    )

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    fun generateKeyPair(): KeyPairBundle {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val privB64 = b64Encode(kp.private.encoded)
        val pubB64 = b64Encode(kp.public.encoded)
        return KeyPairBundle(privB64, pubB64, fingerprintOf(pubB64))
    }

    fun fingerprintOf(publicKeyB64: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(publicKeyB64.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02X".format(it) }
    }

    fun hashPin(pin: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(("gx_pin_v1:$pin").toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun encodeBackupBundle(privateKeyB64: String, publicKeyB64: String): String {
        return "$BACKUP_PREFIX.$privateKeyB64.$publicKeyB64"
    }

    /**
     * Parses and cross-verifies a backup bundle ("GXKEY1.<priv>.<pub>").
     * Returns null if invalid or if private/public keys do not match.
     */
    fun parseAndVerifyBackupBundle(raw: String): KeyPairBundle? {
        val trimmed = raw.trim().replace(Regex("\\s+"), "")
        val parts = trimmed.split(".")
        if (parts.size != 3 || parts[0] != BACKUP_PREFIX) return null
        val privB64 = parts[1]
        val pubB64 = parts[2]
        return runCatching {
            val testMsg = "gx_pair_check_v1".toByteArray(Charsets.UTF_8)
            val kf = KeyFactory.getInstance("EC")
            val priv = kf.generatePrivate(PKCS8EncodedKeySpec(b64Decode(privB64)))
            val pub = kf.generatePublic(X509EncodedKeySpec(b64Decode(pubB64)))

            val signer = Signature.getInstance("SHA256withECDSA")
            signer.initSign(priv)
            signer.update(testMsg)
            val sig = signer.sign()

            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(pub)
            verifier.update(testMsg)
            if (!verifier.verify(sig)) return null

            KeyPairBundle(privB64, pubB64, fingerprintOf(pubB64))
        }.getOrNull()
    }

    /**
     * Extracts a normalized device ID ("GX-XXXX-XXXX-XX") from arbitrary chat text.
     */
    fun extractDeviceId(raw: String): String? {
        val upper = raw.uppercase(Locale.US)
        val formatted = Regex("GX[-\\s_]*([0-9A-F]{4})[-\\s_]*([0-9A-F]{4})[-\\s_]*([0-9A-F]{2})")
            .find(upper)
        if (formatted != null) {
            return "GX-${formatted.groupValues[1]}-${formatted.groupValues[2]}-${formatted.groupValues[3]}"
        }
        val compact = Regex("\\bGX([0-9A-F]{10})\\b").find(upper)
        if (compact != null) {
            val hex = compact.groupValues[1]
            return "GX-${hex.substring(0, 4)}-${hex.substring(4, 8)}-${hex.substring(8, 10)}"
        }
        return null
    }

    fun isValidDeviceId(deviceId: String): Boolean {
        return Regex("^GX-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{2}$").matches(deviceId)
    }

    fun signLicense(
        privateKeyB64: String,
        publicKeyB64: String,
        deviceId: String,
        issuedAtSec: Long,
        expireAtSec: Long,
        planTag: String
    ): SignedLicense {
        val payload = "v1|$deviceId|$expireAtSec|$issuedAtSec|$planTag"
        val payloadBytes = payload.toByteArray(Charsets.UTF_8)

        val kf = KeyFactory.getInstance("EC")
        val priv = kf.generatePrivate(PKCS8EncodedKeySpec(b64Decode(privateKeyB64)))
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(priv)
        signer.update(payloadBytes)
        val sigBytes = signer.sign()

        val code = "$CODE_PREFIX.${b64Encode(payloadBytes)}.${b64Encode(sigBytes)}"

        // Immediate self-check using matching public key
        check(verifyLicense(publicKeyB64, code, deviceId)) { "签发自检失败，请检查密钥对完整性" }

        return SignedLicense(
            code = code,
            deviceId = deviceId,
            issuedAtSec = issuedAtSec,
            expireAtSec = expireAtSec,
            planTag = planTag
        )
    }

    fun verifyLicense(publicKeyB64: String, licenseCode: String, expectedDeviceId: String): Boolean {
        val parts = licenseCode.trim().split(".")
        if (parts.size != 3 || parts[0] != CODE_PREFIX) return false
        return runCatching {
            val payloadBytes = b64Decode(parts[1])
            val sigBytes = b64Decode(parts[2])
            val kf = KeyFactory.getInstance("EC")
            val pub = kf.generatePublic(X509EncodedKeySpec(b64Decode(publicKeyB64)))
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(pub)
            verifier.update(payloadBytes)
            if (!verifier.verify(sigBytes)) return false

            val fields = String(payloadBytes, Charsets.UTF_8).split("|")
            fields.size >= 5 && fields[0] == "v1" && fields[1] == expectedDeviceId
        }.getOrDefault(false)
    }

    /**
     * Fetches authoritative UTC epoch seconds (Binance -> OKX -> HTTPS Date -> fallback local clock).
     */
    suspend fun fetchAuthoritativeEpochSec(): Long = withContext(Dispatchers.IO) {
        fetchBinanceTimeSec()
            ?: fetchOkxTimeSec()
            ?: fetchHttpDateSec("https://www.baidu.com")
            ?: (System.currentTimeMillis() / 1000L)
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

    fun formatDateTime(epochSec: Long): String {
        if (epochSec <= 0L) return "永久有效"
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
        return fmt.format(Date(epochSec * 1000L))
    }

    private fun b64Encode(bytes: ByteArray): String {
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private fun b64Decode(s: String): ByteArray {
        return Base64.decode(s, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }
}
