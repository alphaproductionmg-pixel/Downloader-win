package mg.alphaproduction.opendm.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import mg.alphaproduction.opendm.R
import mg.alphaproduction.opendm.engine.Files
import mg.alphaproduction.opendm.engine.HistoryItem
import mg.alphaproduction.opendm.engine.Manager
import mg.alphaproduction.opendm.util.Fmt
import java.io.File

class HistoryFragment : Fragment() {

    private lateinit var adapter: HistoryAdapter
    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private var uiListener: (() -> Unit)? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_history, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        list = view.findViewById(R.id.historyList)
        empty = view.findViewById(R.id.emptyHistory)

        adapter = HistoryAdapter(
            onShare = { item -> share(item) },
            onRedownload = {
                try {
                    Manager.get(requireContext()).add(it.url)
                    Toast.makeText(requireContext(), "Ajouté à la file", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(requireContext(), e.message, Toast.LENGTH_LONG).show()
                }
            }
        )
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter

        view.findViewById<Button>(R.id.btnClearHistory).setOnClickListener {
            Manager.get(requireContext()).clearHistory()
        }

        val listener: () -> Unit = { refresh() }
        uiListener = listener
        Manager.get(requireContext()).addListener(listener)
        refresh()
    }

    override fun onDestroyView() {
        uiListener?.let { Manager.get(requireContext()).removeListener(it) }
        uiListener = null
        super.onDestroyView()
    }

    fun refresh() {
        if (!isAdded) return
        val items = Manager.get(requireContext()).history.sortedByDescending { it.at }
        adapter.items = items
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        list.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun share(item: HistoryItem) {
        val path = item.path ?: return
        val file = File(path)
        if (!file.exists()) {
            Toast.makeText(requireContext(), "Fichier introuvable", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(
                requireContext(),
                requireContext().packageName + ".fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = Files.mimeOf(path)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Partager"))
        } catch (e: Exception) {
            Toast.makeText(requireContext(), e.message ?: "Partage impossible", Toast.LENGTH_LONG)
                .show()
        }
    }
}

class HistoryAdapter(
    private val onShare: (HistoryItem) -> Unit,
    private val onRedownload: (HistoryItem) -> Unit
) : RecyclerView.Adapter<HistoryAdapter.VH>() {

    var items: List<HistoryItem> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val icon: TextView = view.findViewById(R.id.hIcon)
        val name: TextView = view.findViewById(R.id.hName)
        val sub: TextView = view.findViewById(R.id.hSub)
        val share: TextView = view.findViewById(R.id.hShare)
        val redl: TextView = view.findViewById(R.id.hRedl)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_history, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.icon.text = Fmt.iconFor(item.filename)
        holder.name.text = item.filename ?: item.url
        holder.sub.text = "${Fmt.date(item.at)} · ${Fmt.bytes(item.size)}"
        holder.share.setOnClickListener { onShare(item) }
        holder.redl.setOnClickListener { onRedownload(item) }
    }
}
