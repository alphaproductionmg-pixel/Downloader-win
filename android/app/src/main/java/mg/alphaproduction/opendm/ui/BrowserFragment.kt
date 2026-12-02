package mg.alphaproduction.opendm.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Message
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
import mg.alphaproduction.opendm.R
import mg.alphaproduction.opendm.engine.Files
import mg.alphaproduction.opendm.engine.Manager
import mg.alphaproduction.opendm.util.AdBlock
import java.io.ByteArrayInputStream

class BrowserFragment : Fragment() {

    private var webView: WebView? = null
    private lateinit var urlInput: EditText
    private lateinit var progress: ProgressBar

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

        view.findViewById<TextView>(R.id.bBack).setOnClickListener {
            webView?.takeIf { it.canGoBack() }?.goBack()
        }
        view.findViewById<TextView>(R.id.bForward).setOnClickListener {
            webView?.takeIf { it.canGoForward() }?.goForward()
        }
        view.findViewById<TextView>(R.id.bReload).setOnClickListener { webView?.reload() }
        view.findViewById<TextView>(R.id.bDownload).setOnClickListener { downloadCurrent() }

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
            settings.setSupportMultipleWindows(true)
            settings.mediaPlaybackRequiresUserGesture = false
            settings.userAgentString =
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val url = request?.url?.toString() ?: return false
                    // Navigation vers une pub/traqueur → on n'y va pas.
                    if (AdBlock.isBlocked(url)) return true
                    if (Files.hasDownloadableExt(url)) {
                        download(url, null)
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
                    if (!AdBlock.isBlocked(url)) return null
                    return WebResourceResponse(
                        "text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))
                    )
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    urlInput.setText(url ?: "")
                    view?.evaluateJavascript(AdBlock.cosmeticJs(), null)
                }
            }
            webChromeClient = object : android.webkit.WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    this@BrowserFragment.progress.setProgress(newProgress)
                    this@BrowserFragment.progress.visibility =
                        if (newProgress >= 100) View.INVISIBLE else View.VISIBLE
                }

                // Pop-up : les pubs sont avales, les liens normaux s'ouvrent
                // dans l'onglet courant.
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    val transport = resultMsg?.obj as? WebView.WebTransport ?: return false
                    val ctx = view?.context ?: return false
                    val temp = WebView(ctx)
                    temp.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) {
                            v?.stopLoading()
                            if (url != null && url.startsWith("http") && !AdBlock.isBlocked(url)) {
                                webView?.loadUrl(url)
                            }
                        }
                    }
                    transport.webView = temp
                    return true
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
        webView?.onResume()
    }

    override fun onDestroyView() {
        webView?.destroy()
        webView = null
        super.onDestroyView()
    }
}
