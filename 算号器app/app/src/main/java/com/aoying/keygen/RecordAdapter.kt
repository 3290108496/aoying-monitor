package com.aoying.keygen

import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.aoying.keygen.databinding.ItemLicenseRecordBinding

class RecordAdapter(
    private val onRenew: (KeygenStore.LicenseRecord) -> Unit,
    private val onCopy: (KeygenStore.LicenseRecord) -> Unit,
    private val onDelete: (KeygenStore.LicenseRecord) -> Unit
) : RecyclerView.Adapter<RecordAdapter.VH>() {

    private var items: List<KeygenStore.LicenseRecord> = emptyList()

    fun submit(list: List<KeygenStore.LicenseRecord>) {
        items = list
        notifyDataSetChanged()
    }

    inner class VH(val b: ItemLicenseRecordBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemLicenseRecordBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val rec = items[position]
        val b = holder.b
        val nowSec = System.currentTimeMillis() / 1000L

        b.tvRecRemark.text = rec.remark.ifBlank { "未备注客户" }
        b.tvRecDevice.text = "设备码：${rec.deviceId}"
        b.tvRecDates.text = "到期：${KeygenCrypto.formatDateTime(rec.expireAtSec)} · ${rec.planLabel}"

        when {
            rec.expireAtSec <= 0L -> {
                b.tvRecStatus.text = "永久授权"
                b.tvRecStatus.setTextColor(Color.parseColor("#F0B90B"))
            }
            rec.expireAtSec <= nowSec -> {
                b.tvRecStatus.text = "已过期"
                b.tvRecStatus.setTextColor(Color.parseColor("#F6465D"))
            }
            else -> {
                val remainHours = (rec.expireAtSec - nowSec) / 3600L
                val remainDays = ((rec.expireAtSec - nowSec) + 86399L) / 86400L
                b.tvRecStatus.text = if (remainHours < 24L) "剩余${remainHours.coerceAtLeast(1)}小时" else "剩余${remainDays}天"
                b.tvRecStatus.setTextColor(
                    Color.parseColor(if (remainDays <= 3L) "#F59E0B" else "#0ECB81")
                )
            }
        }

        b.btnRecRenew.setOnClickListener { onRenew(rec) }
        b.btnRecCopy.setOnClickListener { onCopy(rec) }
        b.btnRecDelete.setOnClickListener { onDelete(rec) }
    }
}
