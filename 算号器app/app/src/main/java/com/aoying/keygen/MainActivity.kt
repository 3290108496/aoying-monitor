package com.aoying.keygen

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.aoying.keygen.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: KeygenStore
    private lateinit var recordAdapter: RecordAdapter

    // 0 = permanent; > 0 = days
    private var selectedDays = 30
    private var selectedPlanTag = "M1"
    private var selectedPlanLabel = "月卡30天"
    private var lastGenerated: KeygenCrypto.SignedLicense? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        store = KeygenStore(this)

        setupPinLockIfNeeded()
        setupBottomNav()
        setupGenTab()
        setupRecordsTab()
        setupVaultTab()

        refreshKeyStateUi()
        updateDurationUi()
        refreshRecordsUi()
    }

    private fun setupPinLockIfNeeded() {
        if (store.getPinHash() != null) {
            binding.pinLockOverlay.visibility = View.VISIBLE
            binding.btnPinUnlock.setOnClickListener {
                val pin = binding.etPinUnlock.text.toString().trim()
                if (store.verifyPin(pin)) {
                    binding.pinLockOverlay.visibility = View.GONE
                    binding.etPinUnlock.setText("")
                } else {
                    Toast.makeText(this, "密码错误", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun setupBottomNav() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.tabGen.visibility = if (item.itemId == R.id.nav_gen) View.VISIBLE else View.GONE
            binding.tabRecords.visibility = if (item.itemId == R.id.nav_records) View.VISIBLE else View.GONE
            binding.tabVault.visibility = if (item.itemId == R.id.nav_vault) View.VISIBLE else View.GONE
            if (item.itemId == R.id.nav_records) refreshRecordsUi()
            if (item.itemId == R.id.nav_vault) refreshKeyStateUi()
            true
        }
    }

    private fun setupGenTab() {
        binding.btnQuickInitKey.setOnClickListener {
            generateAndSaveKeyPair(isRegenerate = false)
        }

        binding.tvKeyStatusPill.setOnClickListener {
            binding.bottomNav.selectedItemId = R.id.nav_vault
        }

        binding.btnSmartPaste.setOnClickListener {
            val clip = readClipboardText()
            if (clip.isNullOrBlank()) {
                Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val extracted = KeygenCrypto.extractDeviceId(clip)
            if (extracted != null) {
                binding.etDeviceId.setText(extracted)
                Toast.makeText(this, "已识别设备码：$extracted", Toast.LENGTH_SHORT).show()
            } else {
                binding.etDeviceId.setText(clip.trim())
                Toast.makeText(this, "未检测到 GX-XXXX-XXXX-XX 格式，已直接粘贴", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnDur3.setOnClickListener { selectPresetDuration(3, "D3", "试用3天") }
        binding.btnDur7.setOnClickListener { selectPresetDuration(7, "D7", "周卡7天") }
        binding.btnDur30.setOnClickListener { selectPresetDuration(30, "M1", "月卡30天") }
        binding.btnDur90.setOnClickListener { selectPresetDuration(90, "M3", "季卡90天") }
        binding.btnDur365.setOnClickListener { selectPresetDuration(365, "Y1", "年卡365天") }
        binding.btnDurPerm.setOnClickListener { selectPresetDuration(0, "PERM", "永久卡") }

        binding.etCustomDays.doAfterTextChanged { editable ->
            val raw = editable?.toString()?.trim().orEmpty()
            val d = raw.toIntOrNull()
            if (d != null && d > 0) {
                selectedDays = d
                selectedPlanTag = "D$d"
                selectedPlanLabel = "自定义${d}天"
                updateDurationUi(fromCustom = true)
            }
        }

        binding.btnGenerate.setOnClickListener {
            handleGenerateClicked()
        }

        binding.btnCopyCodeOnly.setOnClickListener {
            val res = lastGenerated ?: return@setOnClickListener
            copyToClipboard("干洗狗庄激活码", res.code)
            Toast.makeText(this, "已复制纯激活码", Toast.LENGTH_SHORT).show()
        }

        binding.btnCopyDeliveryMsg.setOnClickListener {
            val res = lastGenerated ?: return@setOnClickListener
            copyToClipboard("干洗狗庄发货文案", buildDeliveryText(res))
            Toast.makeText(this, "已复制发货文案，直接粘贴发给客户即可", Toast.LENGTH_SHORT).show()
        }
    }

    private fun selectPresetDuration(days: Int, tag: String, label: String) {
        selectedDays = days
        selectedPlanTag = tag
        selectedPlanLabel = label
        if (binding.etCustomDays.text.isNotEmpty()) {
            binding.etCustomDays.setText("")
        }
        updateDurationUi(fromCustom = false)
    }

    private fun updateDurationUi(fromCustom: Boolean = false) {
        fun style(btn: TextView, active: Boolean) {
            btn.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip)
            btn.setTextColor(Color.parseColor(if (active) "#F0B90B" else "#8A9BB5"))
        }
        style(binding.btnDur3, !fromCustom && selectedDays == 3)
        style(binding.btnDur7, !fromCustom && selectedDays == 7)
        style(binding.btnDur30, !fromCustom && selectedDays == 30)
        style(binding.btnDur90, !fromCustom && selectedDays == 90)
        style(binding.btnDur365, !fromCustom && selectedDays == 365)
        style(binding.btnDurPerm, !fromCustom && selectedDays == 0)

        val nowSec = System.currentTimeMillis() / 1000L
        val preview = if (selectedDays == 0) {
            "永久有效"
        } else {
            KeygenCrypto.formatDateTime(nowSec + selectedDays.toLong() * 86400L)
        }
        binding.tvExpirePreview.text = "预计到期：$preview"
    }

    private fun handleGenerateClicked() {
        val priv = store.getPrivateKeyB64()
        val pub = store.getPublicKeyB64()
        if (priv.isNullOrBlank() || pub.isNullOrBlank()) {
            Toast.makeText(this, "请先生成专属密钥对", Toast.LENGTH_SHORT).show()
            binding.bottomNav.selectedItemId = R.id.nav_vault
            return
        }

        val rawInput = binding.etDeviceId.text.toString().trim()
        val deviceId = KeygenCrypto.extractDeviceId(rawInput)
        if (deviceId == null || !KeygenCrypto.isValidDeviceId(deviceId)) {
            Toast.makeText(this, "设备码格式无效，应为 GX-XXXX-XXXX-XX", Toast.LENGTH_LONG).show()
            return
        }
        binding.etDeviceId.setText(deviceId)
        val remark = binding.etRemark.text.toString().trim()

        binding.btnGenerate.isEnabled = false
        binding.btnGenerate.text = "正在联网校时并签发..."

        lifecycleScope.launch {
            runCatching {
                val nowSec = KeygenCrypto.fetchAuthoritativeEpochSec()
                val expireSec = if (selectedDays == 0) 0L else nowSec + selectedDays.toLong() * 86400L
                val signed = KeygenCrypto.signLicense(
                    privateKeyB64 = priv,
                    publicKeyB64 = pub,
                    deviceId = deviceId,
                    issuedAtSec = nowSec,
                    expireAtSec = expireSec,
                    planTag = selectedPlanTag
                )
                store.upsertRecord(
                    KeygenStore.LicenseRecord(
                        id = System.currentTimeMillis(),
                        remark = remark,
                        deviceId = deviceId,
                        licenseCode = signed.code,
                        planLabel = selectedPlanLabel,
                        issuedAtSec = signed.issuedAtSec,
                        expireAtSec = signed.expireAtSec
                    )
                )
                signed
            }.onSuccess { signed ->
                lastGenerated = signed
                binding.resultCard.visibility = View.VISIBLE
                binding.tvResultMeta.text = "$selectedPlanLabel · ${KeygenCrypto.formatDateTime(signed.expireAtSec)}"
                binding.tvResultCode.text = signed.code
                copyToClipboard("干洗狗庄激活码", signed.code)
                refreshRecordsUi()
                Toast.makeText(this@MainActivity, "✅ 已签发并自动复制激活码", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "签发失败：${err.message}", Toast.LENGTH_LONG).show()
            }
            binding.btnGenerate.isEnabled = true
            binding.btnGenerate.text = "⚡ 生成并复制激活码"
        }
    }

    private fun buildDeliveryText(signed: KeygenCrypto.SignedLicense): String {
        val expireTxt = KeygenCrypto.formatDateTime(signed.expireAtSec)
        return """
            【干洗狗庄】专属激活码：
            ${signed.code}
            绑定设备：${signed.deviceId}
            有效期至：$expireTxt
            打开软件点击「粘贴并激活」即可使用。
        """.trimIndent()
    }

    private fun setupRecordsTab() {
        recordAdapter = RecordAdapter(
            onRenew = { rec -> showRenewDialog(rec) },
            onCopy = { rec ->
                copyToClipboard("干洗狗庄激活码", rec.licenseCode)
                Toast.makeText(this, "已复制 ${rec.remark.ifBlank { rec.deviceId }} 的激活码", Toast.LENGTH_SHORT).show()
            },
            onDelete = { rec ->
                AlertDialog.Builder(this)
                    .setTitle("删除记录")
                    .setMessage("确认从本地台账删除 ${rec.remark.ifBlank { rec.deviceId }}？（不会影响已发出的有效码）")
                    .setPositiveButton("删除") { _, _ ->
                        store.deleteRecord(rec.deviceId)
                        refreshRecordsUi()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        )
        binding.rvRecords.layoutManager = LinearLayoutManager(this)
        binding.rvRecords.adapter = recordAdapter

        binding.etSearchRecord.doAfterTextChanged {
            refreshRecordsUi()
        }
    }

    private fun showRenewDialog(rec: KeygenStore.LicenseRecord) {
        val nowSec = System.currentTimeMillis() / 1000L
        val isStillActive = rec.expireAtSec > nowSec
        val options = if (isStillActive) {
            arrayOf(
                "在原到期日上顺延 +30 天（月卡）",
                "从今天起重新算 +30 天（月卡）",
                "在原到期日上顺延 +90 天（季卡）",
                "升级为永久授权"
            )
        } else {
            arrayOf(
                "从今天起续费 +30 天（月卡）",
                "从今天起续费 +90 天（季卡）",
                "从今天起续费 +365 天（年卡）",
                "升级为永久授权"
            )
        }

        AlertDialog.Builder(this)
            .setTitle("续费 · ${rec.remark.ifBlank { rec.deviceId }}")
            .setItems(options) { _, which ->
                val priv = store.getPrivateKeyB64()
                val pub = store.getPublicKeyB64()
                if (priv.isNullOrBlank() || pub.isNullOrBlank()) {
                    Toast.makeText(this, "缺少私钥，请先到「密钥安全」导入或生成", Toast.LENGTH_LONG).show()
                    return@setItems
                }
                lifecycleScope.launch {
                    runCatching {
                        val authNow = KeygenCrypto.fetchAuthoritativeEpochSec()
                        val baseStart = if (isStillActive && (which == 0 || which == 2)) {
                            maxOf(authNow, rec.expireAtSec)
                        } else {
                            authNow
                        }
                        val (expireSec, tag, label) = if (isStillActive) {
                            when (which) {
                                0 -> Triple(baseStart + 30L * 86400L, "M1", "续费月卡30天")
                                1 -> Triple(authNow + 30L * 86400L, "M1", "月卡30天")
                                2 -> Triple(baseStart + 90L * 86400L, "M3", "续费季卡90天")
                                else -> Triple(0L, "PERM", "永久卡")
                            }
                        } else {
                            when (which) {
                                0 -> Triple(authNow + 30L * 86400L, "M1", "月卡30天")
                                1 -> Triple(authNow + 90L * 86400L, "M3", "季卡90天")
                                2 -> Triple(authNow + 365L * 86400L, "Y1", "年卡365天")
                                else -> Triple(0L, "PERM", "永久卡")
                            }
                        }
                        val signed = KeygenCrypto.signLicense(priv, pub, rec.deviceId, authNow, expireSec, tag)
                        store.upsertRecord(
                            rec.copy(
                                id = System.currentTimeMillis(),
                                licenseCode = signed.code,
                                planLabel = label,
                                issuedAtSec = signed.issuedAtSec,
                                expireAtSec = signed.expireAtSec
                            )
                        )
                        signed
                    }.onSuccess { signed ->
                        copyToClipboard("干洗狗庄续费激活码", buildDeliveryText(signed))
                        refreshRecordsUi()
                        Toast.makeText(
                            this@MainActivity,
                            "✅ 续费成功！已复制发货文案（到期 ${KeygenCrypto.formatDateTime(signed.expireAtSec)}）",
                            Toast.LENGTH_LONG
                        ).show()
                    }.onFailure { err ->
                        Toast.makeText(this@MainActivity, "续费签发失败：${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshRecordsUi() {
        val all = store.loadRecords()
        val kw = binding.etSearchRecord.text?.toString()?.trim().orEmpty()
        val filtered = if (kw.isEmpty()) {
            all
        } else {
            all.filter {
                it.remark.contains(kw, ignoreCase = true) || it.deviceId.contains(kw, ignoreCase = true)
            }
        }
        val nowSec = System.currentTimeMillis() / 1000L
        val activeCnt = all.count { it.expireAtSec <= 0L || it.expireAtSec > nowSec }
        val soonCnt = all.count { it.expireAtSec > nowSec && (it.expireAtSec - nowSec) <= 3L * 86400L }
        val expiredCnt = all.count { it.expireAtSec in 1L..nowSec }

        binding.tvRecordsSummary.text = "共 ${all.size} 位客户 · 有效 $activeCnt · 3天内到期 $soonCnt · 已过期 $expiredCnt"
        recordAdapter.submit(filtered)
        binding.tvRecordsEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun setupVaultTab() {
        binding.btnGenerateKeyPair.setOnClickListener {
            if (store.hasKeyPair()) {
                AlertDialog.Builder(this)
                    .setTitle("⚠️ 确认重新生成密钥对？")
                    .setMessage("重新生成后，旧公钥对应的客户端将无法识别新算出的激活码！除非你准备重新打包发布新版客户端，否则不要覆盖。")
                    .setPositiveButton("确认覆盖生成") { _, _ -> generateAndSaveKeyPair(isRegenerate = true) }
                    .setNegativeButton("取消", null)
                    .show()
            } else {
                generateAndSaveKeyPair(isRegenerate = false)
            }
        }

        binding.btnCopyPublicKey.setOnClickListener {
            val pub = store.getPublicKeyB64()
            if (pub.isNullOrBlank()) {
                Toast.makeText(this, "请先生成密钥对", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            copyToClipboard("干洗狗庄公钥", pub)
            Toast.makeText(this, "已复制公钥，发给我写入客户端即可", Toast.LENGTH_LONG).show()
        }

        binding.btnExportPrivateKey.setOnClickListener {
            val priv = store.getPrivateKeyB64()
            val pub = store.getPublicKeyB64()
            if (priv.isNullOrBlank() || pub.isNullOrBlank()) {
                Toast.makeText(this, "尚未生成密钥对", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle("🔐 导出备份私钥")
                .setMessage("备份字符串包含你的最高权限私钥，请妥善保存到私密备忘录，严禁发给他人！确认复制到剪贴板？")
                .setPositiveButton("确认复制备份") { _, _ ->
                    copyToClipboard("干洗狗庄密钥备份", KeygenCrypto.encodeBackupBundle(priv, pub))
                    Toast.makeText(this, "已复制备份密钥（GXKEY1...），请尽快私密保存", Toast.LENGTH_LONG).show()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        binding.btnImportPrivateKey.setOnClickListener {
            val input = EditText(this).apply {
                hint = "粘贴之前导出的 GXKEY1.xxx.yyy 备份字符串"
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#8A9BB5"))
                setPadding(36, 28, 36, 28)
            }
            AlertDialog.Builder(this)
                .setTitle("导入恢复备份密钥")
                .setView(input)
                .setPositiveButton("校验并导入") { _, _ ->
                    val parsed = KeygenCrypto.parseAndVerifyBackupBundle(input.text.toString())
                    if (parsed != null) {
                        store.saveKeyPair(parsed)
                        refreshKeyStateUi()
                        Toast.makeText(this, "✅ 导入成功！密钥指纹 ${parsed.fingerprint}", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this, "格式错误或公私钥不匹配，导入失败", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }

        binding.btnConfigPin.setOnClickListener {
            showPinConfigDialog()
        }
    }

    private fun showPinConfigDialog() {
        val hasPin = store.getPinHash() != null
        val input = EditText(this).apply {
            hint = if (hasPin) "输入新 4~6 位数字密码（留空点确定即关闭密码锁）" else "设置 4~6 位数字密码"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8A9BB5"))
            setPadding(36, 28, 36, 28)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(if (hasPin) "修改 / 关闭启动密码锁" else "开启启动密码锁")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val pin = input.text.toString().trim()
                if (pin.isEmpty()) {
                    store.setPin(null)
                    Toast.makeText(this, "已关闭启动密码锁", Toast.LENGTH_SHORT).show()
                } else if (pin.length in 4..6) {
                    store.setPin(pin)
                    Toast.makeText(this, "已开启启动密码锁", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "请输入 4~6 位数字", Toast.LENGTH_SHORT).show()
                }
                refreshKeyStateUi()
            }
            .setNegativeButton("取消", null)

        if (hasPin) {
            builder.setNeutralButton("直接关闭") { _, _ ->
                store.setPin(null)
                refreshKeyStateUi()
                Toast.makeText(this, "已关闭启动密码锁", Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    private fun generateAndSaveKeyPair(isRegenerate: Boolean) {
        runCatching {
            val bundle = KeygenCrypto.generateKeyPair()
            store.saveKeyPair(bundle)
            bundle
        }.onSuccess { bundle ->
            refreshKeyStateUi()
            copyToClipboard("干洗狗庄公钥", bundle.publicKeyB64)
            val msg = if (isRegenerate) "已重新生成密钥对，新公钥已自动复制" else "✅ 已生成专属密钥对，公钥已自动复制（请顺手备份私钥）"
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }.onFailure { err ->
            Toast.makeText(this, "密钥生成失败：${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshKeyStateUi() {
        val pub = store.getPublicKeyB64()
        val hasKey = store.hasKeyPair()
        if (hasKey && !pub.isNullOrBlank()) {
            val fp = KeygenCrypto.fingerprintOf(pub)
            binding.tvKeyStatusPill.text = "密钥就绪 #$fp"
            binding.tvKeyStatusPill.setTextColor(Color.parseColor("#0ECB81"))
            binding.noKeyBanner.visibility = View.GONE
            binding.tvKeyFingerprint.text = "状态：已就绪（指纹 #$fp）· 私钥仅存本机"
            binding.tvPublicKey.text = pub
        } else {
            binding.tvKeyStatusPill.text = "未初始化密钥"
            binding.tvKeyStatusPill.setTextColor(Color.parseColor("#F6465D"))
            binding.noKeyBanner.visibility = View.VISIBLE
            binding.tvKeyFingerprint.text = "状态：尚未生成密钥对"
            binding.tvPublicKey.text = "（点击下方「生成专属密钥对」一键生成）"
        }

        val hasPin = store.getPinHash() != null
        binding.tvPinStatus.text = if (hasPin) "已开启 · 每次打开算号器需输入密码" else "当前未开启，打开直接算号"
        binding.btnConfigPin.text = if (hasPin) "修改/关闭" else "设置密码"
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun readClipboardText(): String? {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
    }
}
