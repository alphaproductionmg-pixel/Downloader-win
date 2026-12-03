package mg.alphaproduction.opendm

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.snackbar.Snackbar
import mg.alphaproduction.opendm.engine.Files
import mg.alphaproduction.opendm.engine.Manager
import mg.alphaproduction.opendm.ui.BrowserFragment
import mg.alphaproduction.opendm.ui.DownloadsFragment
import mg.alphaproduction.opendm.ui.HistoryFragment
import mg.alphaproduction.opendm.ui.SettingsFragment

class MainActivity : AppCompatActivity() {

    private lateinit var container: android.view.ViewGroup
    private lateinit var bottomNav: BottomNavigationView
    private var currentTab = R.id.nav_downloads
    private var lastClip: String? = null
    private var clipboardListener: ClipboardManager.OnPrimaryClipChangedListener? = null

    private lateinit var downloadsFragment: DownloadsFragment
    private lateinit var browserFragment: BrowserFragment
    private lateinit var historyFragment: HistoryFragment
    private lateinit var settingsFragment: SettingsFragment

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        container = findViewById(R.id.container)
        bottomNav = findViewById(R.id.bottomNav)

        if (savedInstanceState == null) {
            downloadsFragment = DownloadsFragment()
            browserFragment = BrowserFragment()
            historyFragment = HistoryFragment()
            settingsFragment = SettingsFragment()
            supportFragmentManager.beginTransaction()
                .add(R.id.container, downloadsFragment, "downloads")
                .add(R.id.container, browserFragment, "browser")
                .add(R.id.container, historyFragment, "history")
                .add(R.id.container, settingsFragment, "settings")
                .hide(browserFragment)
                .hide(historyFragment)
                .hide(settingsFragment)
                .commit()
        } else {
            downloadsFragment =
                supportFragmentManager.findFragmentByTag("downloads") as DownloadsFragment
            browserFragment = supportFragmentManager.findFragmentByTag("browser") as BrowserFragment
            historyFragment =
                supportFragmentManager.findFragmentByTag("history") as HistoryFragment
            settingsFragment =
                supportFragmentManager.findFragmentByTag("settings") as SettingsFragment
            currentTab = savedInstanceState.getInt("tab", R.id.nav_downloads)
        }

        bottomNav.setOnItemSelectedListener { item ->
            switchTab(item.itemId)
            true
        }
        if (savedInstanceState != null) {
            bottomNav.selectedItemId = currentTab
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTab == R.id.nav_browser && browserFragment.tryGoBack()) {
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })

        requestNotificationPermissionIfNeeded()
        startClipboardWatch()
    }

    private fun switchTab(id: Int) {
        if (id == currentTab) return
        currentTab = id
        val tx = supportFragmentManager.beginTransaction()
        for ((tag, frag) in listOf(
            "downloads" to downloadsFragment,
            "browser" to browserFragment,
            "history" to historyFragment,
            "settings" to settingsFragment
        )) {
            if (frag.isAdded) {
                if (tag == tagOf(id)) tx.show(frag) else tx.hide(frag)
            }
        }
        tx.commit()
        if (id == R.id.nav_history) historyFragment.refresh()
        if (id == R.id.nav_settings) settingsFragment.refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("tab", currentTab)
        super.onSaveInstanceState(outState)
    }

    private fun tagOf(id: Int): String = when (id) {
        R.id.nav_downloads -> "downloads"
        R.id.nav_browser -> "browser"
        R.id.nav_history -> "history"
        else -> "settings"
    }

    // ----------------------------------------------------- notifications

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    100
                )
            }
        }
    }

    // ----------------------------------------------------- presse-papiers

    private fun startClipboardWatch() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            val manager = Manager.get(applicationContext)
            if (!manager.settings.clipboard) return@OnPrimaryClipChangedListener
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
            if (text.isNullOrEmpty() || text == lastClip) return@OnPrimaryClipChangedListener
            lastClip = text
            if (!Files.looksLikeUrl(text) || manager.hasUrl(text)) return@OnPrimaryClipChangedListener
            val view = currentFocus ?: container
            Snackbar.make(view, "URL détectée : $text", Snackbar.LENGTH_LONG)
                .setAction("Télécharger") {
                    try {
                        Manager.get(applicationContext).add(text)
                        Toast.makeText(this, "Ajouté à la file", Toast.LENGTH_SHORT).show()
                        switchTab(R.id.nav_downloads)
                        bottomNav.selectedItemId = R.id.nav_downloads
                    } catch (e: Exception) {
                        Toast.makeText(this, e.message, Toast.LENGTH_LONG).show()
                    }
                }
                .show()
        }
        clipboardListener = listener
        cm.addPrimaryClipChangedListener(listener)
    }

    override fun onDestroy() {
        clipboardListener?.let {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.removePrimaryClipChangedListener(it)
        }
        super.onDestroy()
    }
}
