package mg.alphaproduction.opendm.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.materialswitch.MaterialSwitch
import mg.alphaproduction.opendm.R
import mg.alphaproduction.opendm.engine.Manager
import mg.alphaproduction.opendm.util.BlockedHosts

class SettingsFragment : Fragment() {

    private lateinit var dirView: TextView
    private lateinit var segments: SeekBar
    private lateinit var segmentsVal: TextView
    private lateinit var concurrent: EditText
    private lateinit var limit: EditText
    private lateinit var retries: EditText
    private lateinit var notif: MaterialSwitch
    private lateinit var clipboard: MaterialSwitch

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_settings, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        dirView = view.findViewById(R.id.setDir)
        segments = view.findViewById(R.id.setSegments)
        segmentsVal = view.findViewById(R.id.setSegmentsVal)
        concurrent = view.findViewById(R.id.setConcurrent)
        limit = view.findViewById(R.id.setLimit)
        retries = view.findViewById(R.id.setRetries)
        notif = view.findViewById(R.id.setNotif)
        clipboard = view.findViewById(R.id.setClipboard)

        segments.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                segmentsVal.text = "Valeur : ${progress + 1}"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                if (isAdded) {
                    val value = (sb?.progress ?: 7) + 1
                    Manager.get(requireContext()).updateSettings { this.segments = value }
                }
            }
        })

        concurrent.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) commitNumbers() }
        limit.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) commitNumbers() }
        retries.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) commitNumbers() }

        notif.setOnCheckedChangeListener { _, checked ->
            val value = checked
            Manager.get(requireContext()).updateSettings { this.notifications = value }
        }
        clipboard.setOnCheckedChangeListener { _, checked ->
            val value = checked
            Manager.get(requireContext()).updateSettings { this.clipboard = value }
        }

        // Domaines bloqués définitivement via le dialogue « lien extérieur ».
        val blockedLabel = view.findViewById<TextView>(R.id.setBlockedLabel)
        fun refreshBlocked() {
            blockedLabel.text =
                getString(R.string.settings_blocked) + " (" + BlockedHosts.count() + ")"
        }
        refreshBlocked()
        view.findViewById<Button>(R.id.btnClearBlocked).setOnClickListener {
            BlockedHosts.clear(requireContext())
            refreshBlocked()
            Toast.makeText(
                requireContext(),
                "Tous les domaines ont été débloqués",
                Toast.LENGTH_SHORT
            ).show()
        }

        view.findViewById<Button>(R.id.btnResetDir).setOnClickListener {
            val manager = Manager.get(requireContext())
            val dir = requireContext()
                .getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
                ?.absolutePath ?: requireContext().filesDir.absolutePath
            val dirValue = dir
            manager.updateSettings { this.dir = dirValue }
            dirView.text = dir
            Toast.makeText(requireContext(), "Dossier réinitialisé", Toast.LENGTH_SHORT).show()
        }

        refresh()
    }

    private fun commitNumbers() {
        if (!isAdded) return
        val manager = Manager.get(requireContext())
        val conc = concurrent.text.toString().toIntOrNull()
        val lim = limit.text.toString().toIntOrNull()
        val ret = retries.text.toString().toIntOrNull()
        manager.updateSettings {
            if (conc != null) this.maxConcurrent = conc.coerceAtLeast(0)
            if (lim != null) this.limitKbps = lim.coerceAtLeast(0)
            if (ret != null) this.retries = ret.coerceIn(0, 50)
        }
    }

    fun refresh() {
        if (!isAdded) return
        val s = Manager.get(requireContext()).settings
        dirView.text = s.dir
        segments.progress = (s.segments - 1).coerceIn(0, 31)
        segmentsVal.text = "Valeur : ${s.segments}"
        if (concurrent.text.isNullOrBlank()) concurrent.setText(s.maxConcurrent.toString())
        if (limit.text.isNullOrBlank()) limit.setText(s.limitKbps.toString())
        if (retries.text.isNullOrBlank()) retries.setText(s.retries.toString())
        notif.isChecked = s.notifications
        clipboard.isChecked = s.clipboard
    }
}
