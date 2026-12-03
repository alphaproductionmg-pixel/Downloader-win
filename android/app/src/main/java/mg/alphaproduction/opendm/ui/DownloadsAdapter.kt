package mg.alphaproduction.opendm.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import mg.alphaproduction.opendm.R
import mg.alphaproduction.opendm.engine.DownloadTask
import mg.alphaproduction.opendm.engine.Status
import mg.alphaproduction.opendm.util.Fmt

class DownloadsAdapter(
    private val onAction: (DownloadTask, String) -> Unit
) : RecyclerView.Adapter<DownloadsAdapter.VH>() {

    var items: List<DownloadTask> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val icon: TextView = view.findViewById(R.id.itemIcon)
        val name: TextView = view.findViewById(R.id.itemName)
        val sub: TextView = view.findViewById(R.id.itemSub)
        val pct: TextView = view.findViewById(R.id.itemPct)
        val bar: ProgressBar = view.findViewById(R.id.itemBar)
        val status: TextView = view.findViewById(R.id.itemStatus)
        val toggle: TextView = view.findViewById(R.id.btnToggle)
        val cancel: TextView = view.findViewById(R.id.btnCancel)
        val share: TextView = view.findViewById(R.id.btnShare)
        val remove: TextView = view.findViewById(R.id.btnRemove)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_download, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val t = items[position]
        val ctx = holder.itemView.context

        holder.icon.text = Fmt.iconFor(t.filename)
        holder.name.text = t.filename ?: t.url
        holder.name.contentDescription = t.url

        val sub = buildString {
            if (t.total > 0) append("${Fmt.bytes(t.received)} / ${Fmt.bytes(t.total)}")
            else if (t.received > 0) append(Fmt.bytes(t.received))
            if (t.segPlans.size > 1 && t.status == Status.ACTIVE) {
                if (isNotEmpty()) append(" · ")
                append("${t.segPlans.size} segments")
            }
        }
        holder.sub.text = sub

        // barre de progression
        holder.bar.isIndeterminate = t.status == Status.ACTIVE && t.total <= 0
        when {
            t.status == Status.COMPLETED -> {
                holder.bar.progress = 1000
                holder.pct.text = "100 %"
            }
            t.total > 0 -> {
                val p = ((t.received * 1000) / t.total).toInt().coerceIn(0, 1000)
                holder.bar.progress = p
                holder.pct.text = "${p / 10} %"
            }
            t.received > 0 -> {
                holder.bar.progress = 0
                holder.pct.text = Fmt.bytes(t.received)
            }
            else -> {
                holder.bar.progress = 0
                holder.pct.text = "—"
            }
        }

        // statut + vitesse
        val (statusText, color) = when (t.status) {
            Status.QUEUED -> "En attente" to ctx.getColor(R.color.dim)
            Status.ACTIVE -> {
                val eta = Fmt.eta(t.received, t.total, t.speed)
                val s = buildString {
                    append(Fmt.speed(t.speed))
                    if (eta != null) append(" · restant $eta")
                }
                s to ctx.getColor(R.color.primary)
            }
            Status.PAUSED -> "En pause" to ctx.getColor(R.color.warn)
            Status.COMPLETED -> "Terminé" to ctx.getColor(R.color.ok)
            Status.ERROR -> (t.error ?: "Erreur").take(60) to ctx.getColor(R.color.err)
            Status.CANCELED -> "Annulé" to ctx.getColor(R.color.dim)
        }
        holder.status.text = statusText
        holder.status.setTextColor(color)

        // boutons d'action
        when (t.status) {
            Status.QUEUED, Status.ACTIVE -> {
                holder.toggle.visibility = View.VISIBLE
                holder.toggle.text = "⏸"
                holder.toggle.contentDescription = "Mettre en pause"
                holder.cancel.visibility = View.VISIBLE
                holder.share.visibility = View.GONE
            }
            Status.PAUSED, Status.ERROR, Status.CANCELED -> {
                holder.toggle.visibility = View.VISIBLE
                holder.toggle.text = "▶"
                holder.toggle.contentDescription = "Reprendre"
                holder.cancel.visibility = View.GONE
                holder.share.visibility = View.GONE
            }
            Status.COMPLETED -> {
                holder.toggle.visibility = View.GONE
                holder.cancel.visibility = View.GONE
                holder.share.visibility = View.VISIBLE
            }
        }
        holder.remove.visibility = View.VISIBLE

        holder.toggle.setOnClickListener { onAction(t, "toggle") }
        holder.cancel.setOnClickListener { onAction(t, "cancel") }
        holder.share.setOnClickListener { onAction(t, "share") }
        holder.remove.setOnClickListener { onAction(t, "remove") }
        holder.name.setOnClickListener { onAction(t, "open") }
    }
}
