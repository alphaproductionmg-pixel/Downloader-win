package mg.alphaproduction.opendm.util

import java.net.URI

/**
 * Bloqueur de pubs / traqueurs du navigateur intégré.
 * Liste statique écrite à la main (aucun téléchargement externe).
 * ⚠️ Garder en miroir avec src/main/adblock.js (mêmes domaines).
 */
object AdBlock {

    /** Hôtes exacts : bloquer un domaine parent bloquerait des sites légitimes. */
    private val EXACT: Set<String> = setOf(
        "adservice.google.com",
        "pagead.google.com",
        "ads.yahoo.com",
        "adserver.yahoo.com",
        "analytics.tiktok.com",
        "ads.twitter.com",
        "ads.linkedin.com",
        "bat.bing.com"
    )

    /** Domaines bloqués (y compris tous les sous-domaines). */
    private val DOMAINS: Set<String> = setOf(
        "aclktrkr.com",
        "adcash.com",
        "adcolony.com",
        "adform.net",
        "adnxs.com",
        "adroll.com",
        "adskeeper.com",
        "adsrvr.org",
        "adsterra.com",
        "adtech.com",
        "advertising.com",
        "adjust.com",
        "agkn.com",
        "amplitude.com",
        "amazon-adsystem.com",
        "applovin.com",
        "appsflyer.com",
        "assoc-amazon.com",
        "bidvertiser.com",
        "bluekai.com",
        "branch.io",
        "buysellads.com",
        "carbonads.com",
        "casalemedia.com",
        "chartboost.com",
        "clarity.ms",
        "clickadu.com",
        "cloudflareinsights.com",
        "connect.facebook.net",
        "contextweb.com",
        "crazyegg.com",
        "criteo.com",
        "criteo.net",
        "demdex.net",
        "doubleclick.net",
        "doubleverify.com",
        "exelator.com",
        "exoclick.com",
        "exosrv.com",
        "everesttech.net",
        "flurry.com",
        "fullstory.com",
        "google-analytics.com",
        "googleadservices.com",
        "googletagmanager.com",
        "googlesyndication.com",
        "googletagservices.com",
        "hilltopads.net",
        "hotjar.com",
        "inmobi.com",
        "ironsource.com",
        "juicyads.com",
        "krxd.net",
        "matomo.org",
        "media.net",
        "mgid.com",
        "mixpanel.com",
        "moat.com",
        "moatads.com",
        "mopub.com",
        "mouseflow.com",
        "openx.net",
        "optimizely.com",
        "outbrain.com",
        "plugrush.com",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "pubmatic.com",
        "quantcast.com",
        "quantserve.com",
        "revcontent.com",
        "rlcdn.com",
        "rubiconproject.com",
        "scorecardresearch.com",
        "segment.io",
        "serving-sys.com",
        "sharethis.com",
        "startappservice.com",
        "supersonicads.com",
        "taboola.com",
        "teads.tv",
        "trafficjunky.com",
        "unityads.unity3d.com",
        "vungle.com",
        "vwo.com",
        "yieldmanager.com",
        "yllix.com",
        "zedo.com"
    )

    /** Vrai si l'hôte (ou un parent) appartient à la liste. */
    fun hostBlocked(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        val h = host.lowercase()
        if (h in EXACT || h in DOMAINS) return true
        // Remonte les labels : sub.doubleclick.net → doubleclick.net
        var i = h.indexOf('.')
        while (i >= 0) {
            val parent = h.substring(i + 1)
            if (parent in DOMAINS) return true
            i = h.indexOf('.', i + 1)
        }
        return false
    }

    /** Hôte de l'URL, ou null si illisible. */
    fun hostOf(url: String): String? = try {
        URI(url.trim()).host
    } catch (_: Exception) {
        null
    }

    /** Signatures de chemin : pubs/traqueurs servis en first-party (faux positifs rares). */
    private val PATH_PATTERNS = listOf(
        "/pagead/", "/adsbygoogle", "/adserver", "/adsense/", "/popunder",
        "/adframe", "/ads.php", "/ad.php", "/bannerad", "/securepubads", "/gampad/"
    )

    /** Vrai si l'URL pointe vers un domaine publicitaire / traqueur (domaine ou chemin). */
    fun isBlocked(url: String): Boolean {
        if (hostBlocked(hostOf(url))) return true
        val path = try {
            URI(url.trim()).path ?: ""
        } catch (_: Exception) {
            ""
        }
        val p = path.lowercase()
        return PATH_PATTERNS.any { p.contains(it) }
    }

    /** CSS cosmétique : masque les emplacements publicitaires restés vides. */
    const val COSMETIC_CSS: String =
        "ins.adsbygoogle,.adsbygoogle,ins[id^=aswift_],iframe[id^=aswift_]," +
            "div[id^=div-gpt-ad],div[id^=google_ads],.ad-banner,.ad-container," +
            ".ads-wrapper,.ads-container,[data-ad-slot],[data-ad-client]," +
            ".sponsored-post,.taboola,.OUTBRAIN,.outbrain,amp-ad,.sticky-ad,#sticky-ad"

    /** Injecte le CSS cosmétique une seule fois dans la page. */
    fun cosmeticJs(): String =
        "(function(){if(document.getElementById('__opendm_ad'))return;" +
            "var s=document.createElement('style');s.id='__opendm_ad';" +
            "s.textContent='" + COSMETIC_CSS + "';" +
            "(document.head||document.documentElement).appendChild(s);})()"
}
