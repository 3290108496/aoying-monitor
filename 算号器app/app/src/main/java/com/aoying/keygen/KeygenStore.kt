package com.aoying.keygen

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

class KeygenStore(context: Context) {

    data class LicenseRecord(
        val id: Long,
        val remark: String,
        val deviceId: String,
        val licenseCode: String,
        val planLabel: String,
        val issuedAtSec: Long,
        val expireAtSec: Long
    )

    private val prefs = context.applicationContext.getSharedPreferences("ganxi_keygen_vault", Context.MODE_PRIVATE)
    private val gson = Gson()

    fun hasKeyPair(): Boolean {
        return !getPrivateKeyB64().isNullOrBlank() && !getPublicKeyB64().isNullOrBlank()
    }

    fun getPrivateKeyB64(): String? = prefs.getString(KEY_PRIV, null)

    fun getPublicKeyB64(): String? = prefs.getString(KEY_PUB, null)

    fun saveKeyPair(bundle: KeygenCrypto.KeyPairBundle) {
        prefs.edit()
            .putString(KEY_PRIV, bundle.privateKeyB64)
            .putString(KEY_PUB, bundle.publicKeyB64)
            .apply()
    }

    fun getPinHash(): String? = prefs.getString(KEY_PIN_HASH, null)

    fun setPin(pin: String?) {
        if (pin.isNullOrBlank()) {
            prefs.edit().remove(KEY_PIN_HASH).apply()
        } else {
            prefs.edit().putString(KEY_PIN_HASH, KeygenCrypto.hashPin(pin)).apply()
        }
    }

    fun verifyPin(input: String): Boolean {
        val saved = getPinHash() ?: return true
        return KeygenCrypto.hashPin(input) == saved
    }

    fun loadRecords(): List<LicenseRecord> {
        val json = prefs.getString(KEY_RECORDS, null) ?: return emptyList()
        return runCatching {
            val type = object : TypeToken<List<LicenseRecord>>() {}.type
            gson.fromJson<List<LicenseRecord>>(json, type) ?: emptyList()
        }.getOrDefault(emptyList())
    }

    fun upsertRecord(record: LicenseRecord) {
        val list = loadRecords().toMutableList()
        val existingIdx = list.indexOfFirst { it.deviceId.equals(record.deviceId, ignoreCase = true) }
        if (existingIdx >= 0) {
            val oldRemark = list[existingIdx].remark
            val finalRemark = record.remark.ifBlank { oldRemark }
            list.removeAt(existingIdx)
            list.add(0, record.copy(remark = finalRemark))
        } else {
            list.add(0, record)
        }
        saveRecords(list)
    }

    fun deleteRecord(deviceId: String) {
        val list = loadRecords().filterNot { it.deviceId.equals(deviceId, ignoreCase = true) }
        saveRecords(list)
    }

    private fun saveRecords(list: List<LicenseRecord>) {
        prefs.edit().putString(KEY_RECORDS, gson.toJson(list)).apply()
    }

    companion object {
        private const val KEY_PRIV = "ec_priv_b64"
        private const val KEY_PUB = "ec_pub_b64"
        private const val KEY_PIN_HASH = "pin_hash"
        private const val KEY_RECORDS = "license_records_json"
    }
}
