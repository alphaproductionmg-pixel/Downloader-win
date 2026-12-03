package mg.alphaproduction.opendm.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import mg.alphaproduction.opendm.R
import mg.alphaproduction.opendm.engine.DownloadTask
import mg.alphaproduction.opendm.engine.Files
import mg.alphaproduction.opendm.engine.Manager
import mg.alphaproduction.opendm.engine.Status
import mg.alphaproduction.opendm.util.Fmt
import java.io.File

class DownloadsFragment : Fragment() {

    private lateinit var adapter: DownloadsAdapter
    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private lateinit var globalSpeed: TextView
    private lateinit var quickUrl: EditText
    private var uiListener: (() -> Unit)? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_downloads, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        list = view.findViewById(R.id.downloadList)
        empty = view.findViewById(R.id.emptyDownloads)
        globalSpeed = view.findViewById(R.id.globalSpeed)
        quickUrl = view.findViewById(R.id.quickUrl)

        adapter = DownloadsAdapter { task, action -> handleAction(task, action) }
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter

        view.findViewById<Button>(R.id.btnAdd).setOnClickListener { addFromInput() }
        view.findViewById<Button>(R.id.btnPauseAll).setOnClickListener {
            Manager.get(requireContext()).pauseAll()
        }
        view.findViewById<Button>(R.id.btnResumeAll).setOnClickListener {
            Manager.get(requireContext()).resumeAll()
        }
        view.findViewById<Button>(R.id.btnClearDone).setOnClickListener {
            Manager.get(requireContext()).clearTerminal()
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
        val manager = Manager.get(requireContext())
        adapter.items = manager.tasks.toList()
        empty.visibility = if (manager.tasks.isEmpty()) View.VISIBLE else View.GONE
        list.visibility = if (manager.tasks.isEmpty()) View.GONE else View.VISIBLE
        val speed = manager.globalSpeed()
        globalSpeed.text = buildString {
            val active = manager.tasks.count { it.status == Status.ACTIVE }
            val queued = manager.tasks.count { it.status == Status.QUEUED }
            if (active > 0) append("$active en cours · ")
            if (queued > 0) append("$queued en attente · ")
            append(Fmt.speed(speed))
        }
    }

    private fun addFromInput() {
        val text = quickUrl.text.toString()
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return
        var ok = 0
        var err: String? = null
        for (line in lines) {
            try {
                Manager.get(requireContext()).add(line)
                ok++
            } catch (e: Exception) {
                err = e.message
            }
        }
        if (ok > 0) {
            quickUrl.setText("")
            Toast.makeText(requireContext(), "$ok ajouté(s) à la file", Toast.LENGTH_SHORT).show()
        }
        if (err != null) Toast.makeText(requireContext(), err, Toast.LENGTH_LONG).show()
    }

    private fun handleAction(task: DownloadTask, action: String) {
        val manager = Manager.get(requireContext())
        when (action) {
            "toggle" -> when (task.status) {
                Status.QUEUED, Status.ACTIVE -> manager.pause(task.id)
                else -> manager.resume(task.id)
            }
            "cancel" -> manager.cancel(task.id)
            "remove" -> manager.remove(task.id)
            "share" -> shareFile(task)
            "open" -> if (task.status == Status.COMPLETED) shareFile(task)
        }
    }

    private fun shareFile(task: DownloadTask) {
        val path = task.finalPath ?: return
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
            startActivity(Intent.createChooser(intent, "Partager ${task.filename ?: "le fichier"}"))
        } catch (e: Exception) {
            Toast.makeText(requireContext(), e.message ?: "Partage impossible", Toast.LENGTH_LONG)
                .show()
        }
    }
}
