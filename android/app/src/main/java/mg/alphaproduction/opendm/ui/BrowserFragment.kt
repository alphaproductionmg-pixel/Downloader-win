package mg.alphaproduction.opendm.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import mg.alphaproduction.opendm.R
import mg.alphaproduction.opendm.engine.Files
import mg.alphaproduction.opendm.engine.Manager
import mg.alphaproduction.opendm.util.AdBlock
import mg.alphaproduction.opendm.util.BlockedHosts
import org.json.JSONArray
import org.json.JSONTokener
import java.io.ByteArrayInputStream

class BrowserFragment : Fragment() {

    private var webView: WebView? = null
    private lateinit var urlInput: EditText
    private lateinit var progress: ProgressBar

    /** Dialogue « lien extérieur » ouvert en ce moment. */
    private var linkDialogShowing = false

    /** Nombre de vidéos détectées sur la page courante. */
    private var videoCount = 0

    /** Rescan différé pour les vidéos chargées en retard. */
    private val scanRunnable = Runnable { scanVideos() }

    /** Détecte les vidéos et liens de fichiers vidéo de la page (renvoie du JSON). */
    private val videoScanJs: String = """
        (function(){
          var out=[],seen={};
          function add(u,k){ if(!u||seen[u])return; if(!/^https?:/i.test(u))return; seen[u]=1; out.push({u:u,k:k}); }
          var vids=document.querySelectorAll('video');
          for(var i=0;i<vids.length;i++){
            var v=vids[i];
            add(v.currentSrc||v.src||'','video');
            var ss=v.querySelectorAll('source');
            for(var j=0;j<ss.length;j++){ add(ss[j].src||'','video'); }
          }
          var as=document.querySelectorAll('a[href]');
          for(var i=0;i<as.length;i++){
            var h=as[i].href;
            if(/\.(mp4|webm|mkv|avi|mov|m4v|flv|3gp|ts|mpg|mpeg|wmv)(\?|#|$)/i.test(h)) add(h,'lien');
          }
          return JSON.stringify(out);
        })()
    """.trimIndent()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_browser, container, false)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        webView = view.findViewById(R.id.webView)
        urlInput = view.findViewById(R.id.bUrl)
        progress = view.findViewById(R.id.bProgress)
        linkDialogShowing = false

        view.findViewById<TextView>(R.id.bBack).setOnClickListener {
            webView?.takeIf { it.canGoBack() }?.goBack()
        }
        view.findViewById<TextView>(R.id.bForward).setOnClickListener {
            webView?.takeIf { it.canGoForward() }?.goForward()
        }
        view.findViewById<TextView>(R.id.bReload).setOnClickListener { webView?.reload() }
        view.findViewById<TextView>(R.id.bDownload).setOnClickListener { downloadCurrent() }

        // Indicateur de vidéos : rescan à la demande puis liste de téléchargement.
        view.findViewById<TextView>(R.id.bVideos).apply {
            alpha = 0.35f
            setOnClickListener { scanVideosAndShow() }
        }

        urlInput.setOnEditorActionListener { _, _, _ ->
            var v = urlInput.text.toString().trim()
            if (v.isNotEmpty()) {
                if (!v.startsWith("http://", true) && !v.startsWith("https://", true)) {
                    v = if (Regex("^[\\w.-]+\\.[a-z]{2,}", RegexOption.IGNORE_CASE).containsMatchIn(v)) {
                        "https://$v"
                    } else {
                        "https://www.google.com/search?q=" + java.net.URLEncoder.encode(v, "UTF-8")
                    }
                }
                webView?.loadUrl(v)
            }
            true
        }

        webView?.apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.userAgentString =
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val url = request?.url?.toString() ?: return false
                    // Dialogue en cours → navigation gelée jusqu'à la décision.
                    if (linkDialogShowing) return true
                    // Pub/traqueur (liste intégrée ou blocage permanent) → on n'y va pas.
                    if (blockedUrl(url)) return true
                    // Pop-ups vides et schémas non-web → avales.
                    if (url.startsWith("about:", true) || url.startsWith("javascript:", true) ||
                        url.startsWith("data:", true) || url.startsWith("blob:", true) ||
                        url.startsWith("intent:", true)
                    ) {
                        return true
                    }
                    // Fichier téléchargeable (vidéo, archive…) → téléchargement direct.
                    if (Files.hasDownloadableExt(url)) {
                        download(url, null)
                        return true
                    }
                    // Redirections automatiques (google.com → www…) : jamais de
                    // dialogue et jamais de blocage — sinon la navigation meurt
                    // et la demande tourne en boucle (aucun site ne s'ouvre).
                    if (request?.isRedirect == true) return false
                    // Lien extérieur après clic → on montre l'URL et on demande :
                    // Ouvrir ou Bloquer définitivement.
                    if (isExternal(view?.url, url)) {
                        confirmExternalLink(url)
                        return true
                    }
                    return false
                }

                // Filtre les requêtes sous-jacentes (images, iframes, pixels…).
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val url = request?.url?.toString() ?: return null
                    if (!blockedUrl(url)) return null
                    return WebResourceResponse(
                        "text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))
                    )
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    // Filet de sécurité : une page qui se charge prouve qu'aucune
                    // navigation n'est gelée par un dialogue oublié.
                    linkDialogShowing = false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    urlInput.setText(url ?: "")
                    view?.evaluateJavascript(AdBlock.cosmeticJs(), null)
                    // Scan immédiat + rescan différé (vidéos chargées en retard).
                    view?.removeCallbacks(scanRunnable)
                    scanVideos()
                    view?.postDelayed(scanRunnable, 2500)
                }
            }
            webChromeClient = object : android.webkit.WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    this@BrowserFragment.progress.setProgress(newProgress)
                    this@BrowserFragment.progress.visibility =
                        if (newProgress >= 100) View.INVISIBLE else View.VISIBLE
                }
            }
            // Toute demande de téléchargement du WebView est capturée.
            setDownloadListener { url, _userAgent, _contentDisposition, mimeType, _contentLength ->
                val name = Files.fromDisposition(_contentDisposition) ?: Files.fromUrl(url)
                download(url, name)
            }
            loadUrl("file:///android_asset/start.html")
        }
    }

    // ------------------------------------------------- blocage (permanent)

    /** Liste intégrée + blocages définitifs de l'utilisateur. */
    private fun blockedUrl(url: String): Boolean =
        AdBlock.isBlocked(url) || BlockedHosts.contains(AdBlock.hostOf(url))

    /** true si target appartient à un autre domaine que la page courante. */
    private fun isExternal(from: String?, target: String): Boolean {
        val toHost = AdBlock.hostOf(target) ?: return false
        val fromHost = from?.let { AdBlock.hostOf(it) } ?: return true
        return baseDomain(fromHost) != baseDomain(toHost)
    }

    /** Domaine « racine » grossier (deux derniers labels : www.site.com → site.com). */
    private fun baseDomain(host: String): String {
        val labels = host.split('.')
        return if (labels.size <= 2) host else labels.takeLast(2).joinToString(".")
    }

    /** Affiche l'URL du lien et demande : Ouvrir ou Bloquer définitivement. */
    private fun confirmExternalLink(url: String) {
        if (linkDialogShowing) return
        try {
            val ctx = context
            if (ctx == null || view == null) {
                // Pas de contexte pour le dialogue → on ouvre quand même le lien.
                webView?.loadUrl(url)
                return
            }
            linkDialogShowing = true
            val host = AdBlock.hostOf(url) ?: url
            MaterialAlertDialogBuilder(ctx)
                .setTitle("🔗 Lien extérieur")
                .setMessage(
                    "Un clic a demandé l'ouverture de ce lien :\n\n$url\n\n" +
                        "Voulez-vous l'ouvrir, ou bloquer définitivement ce domaine ?"
                )
                .setPositiveButton("Ouvrir") { _, _ ->
                    webView?.loadUrl(url)
                }
                .setNegativeButton("Bloquer définitivement") { _, _ ->
                    BlockedHosts.add(ctx, host)
                    Toast.makeText(
                        ctx, "🚫 Domaine bloqué : $host — Réglages pour débloquer",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                // Tous les chemins de fermeture libèrent la navigation.
                .setOnDismissListener { linkDialogShowing = false }
                .show()
        } catch (e: Exception) {
            // Dialogue impossible → on n'empêche jamais l'utilisateur de naviguer.
            linkDialogShowing = false
            webView?.loadUrl(url)
        }
    }

    // ------------------------------------------------- vidéos détectées

    /** Rescan de la page et mise à jour du badge. */
    private fun scanVideos() {
        val wv = webView ?: return
        wv.evaluateJavascript(videoScanJs) { result ->
            if (view == null) return@evaluateJavascript
            updateVideoBadge(parseVideos(result).size)
        }
    }

    /** Rescan puis ouverture de la liste si des vidéos sont trouvées. */
    private fun scanVideosAndShow() {
        val wv = webView ?: return
        wv.evaluateJavascript(videoScanJs) { result ->
            if (view == null) return@evaluateJavascript
            val list = parseVideos(result)
            updateVideoBadge(list.size)
            if (list.isEmpty()) {
                Toast.makeText(
                    requireContext(),
                    "Aucune vidéo détectée sur cette page",
                    Toast.LENGTH_SHORT
                ).show()
                return@evaluateJavascript
            }
            showVideoList(list)
        }
    }

    /** Analyse le JSON renvoyé par videoScanJs. */
    private fun parseVideos(result: String?): List<Pair<String, String>> {
        if (result.isNullOrBlank() || result == "null") return emptyList()
        return try {
            val outer = JSONTokener(result).nextValue()
            val arr = when (outer) {
                is String -> JSONArray(outer)
                is JSONArray -> outer
                else -> return emptyList()
            }
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val u = o.optString("u")
                val k = o.optString("k")
                if (u.isNotEmpty()) u to k else null
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun updateVideoBadge(n: Int) {
        val b = view?.findViewById<TextView>(R.id.bVideos) ?: return
        videoCount = n
        if (n > 0) {
            b.text = "🎬 $n"
            b.alpha = 1f
            b.visibility = View.VISIBLE
        } else {
            b.text = "🎬"
            b.alpha = 0.35f
            b.visibility = View.VISIBLE
        }
    }

    /** Liste des vidéos détectées : un clic = téléchargement. */
    private fun showVideoList(list: List<Pair<String, String>>) {
        val ctx = context ?: return
        val labels = list.map { (u, k) ->
            val name = Files.fromUrl(u)
                ?: u.removePrefix("https://").removePrefix("http://").take(70)
            (if (k == "video") "🎬 " else "📎 ") + name
        }.toTypedArray()
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Vidéos détectées (${list.size})")
            .setItems(labels) { _, which ->
                val (u, _) = list[which]
                download(u, Files.fromUrl(u))
            }
            .setNegativeButton("Fermer", null)
            .show()
    }

    // ------------------------------------------------------------- divers

    private fun download(url: String, filename: String?) {
        try {
            Manager.get(requireContext()).add(url, filename)
            Toast.makeText(requireContext(), "Ajouté à la file : ${filename ?: url}", Toast.LENGTH_SHORT)
                .show()
        } catch (e: Exception) {
            Toast.makeText(requireContext(), e.message ?: "Erreur", Toast.LENGTH_LONG).show()
        }
    }

    private fun downloadCurrent() {
        val url = webView?.url ?: return
        if (url.startsWith("file://")) {
            Toast.makeText(requireContext(), "Page locale — ouvrez un site web", Toast.LENGTH_SHORT)
                .show()
            return
        }
        download(url, null)
    }

    /** Retour navigateur — true si géré. */
    fun tryGoBack(): Boolean {
        val wv = webView ?: return false
        return if (wv.canGoBack()) {
            wv.goBack()
            true
        } else {
            false
        }
    }

    override fun onPause() {
        webView?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
    }

    override fun onDestroyView() {
        webView?.removeCallbacks(scanRunnable)
        webView?.destroy()
        webView = null
        super.onDestroyView()
    }
}
