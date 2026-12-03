package mg.alphaproduction.opendm.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdBlockTest {

    @Test
    fun bloqueLesDomainesPublicitaires() {
        val blocked = listOf(
            "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
            "https://ad.doubleclick.net/n.gif?id=1",
            "https://securepubads.g.doubleclick.net/tag/js/gpt.js",
            "https://adservice.google.com/pagead/ads",
            "https://static.taboola.com/taboola.js",
            "https://widgets.outbrain.com/outbrain.js",
            "https://www.google-analytics.com/analytics.js",
            "https://connect.facebook.net/en_US/fbevents.js",
            "https://c.clarity.ms/tag.js",
            "http://popads.net/show?site=1",
            "https://cdn.adnxs.com/seg.js"
        )
        for (url in blocked) {
            assertTrue("devrait bloquer : $url", AdBlock.isBlocked(url))
        }
    }

    @Test
    fun laissePasserLesSitesNormaux() {
        val allowed = listOf(
            "https://github.com/alphaproductionmg-pixel/Downloader-win",
            "https://www.google.com/search?q=telecharger",
            "https://example.com/page.html",
            "https://mydoubleclick.example.org/x",
            "https://doubleclick.net.evil.com/x",
            "file:///android_asset/start.html",
            "https://media.example.org/video.mp4"
        )
        for (url in allowed) {
            assertFalse("devrait laisser passer : $url", AdBlock.isBlocked(url))
        }
    }

    @Test
    fun lesSousDomainesSuiventLeurDomaineParent() {
        assertTrue(AdBlock.isBlocked("https://ad.doubleclick.net/n.gif"))
        assertTrue(AdBlock.isBlocked("https://googleads.g.doubleclick.net/pagead/ads"))
        assertFalse(AdBlock.isBlocked("https://doubleclick.example.com/x"))
    }

    @Test
    fun bloqueLesCheminsPublicitairesFirstParty() {
        assertTrue(AdBlock.isBlocked("https://site-exemple.com/pagead/ads.js"))
        assertTrue(AdBlock.isBlocked("https://site-exemple.com/adsense/zone1.js"))
        assertTrue(AdBlock.isBlocked("https://site-exemple.com/ads.php?id=1"))
        assertTrue(AdBlock.isBlocked("https://site-exemple.com/gampad/ads"))
        assertFalse(AdBlock.isBlocked("https://site-exemple.com/blog/article/page/2"))
        assertFalse(AdBlock.isBlocked("https://site-exemple.com/download.php?f=1"))
        assertFalse(AdBlock.isBlocked("https://site-exemple.com/produits/adaptateur"))
    }

    @Test
    fun blocagePermanentUtilisateurParseEtMatch() {
        val set = BlockedHosts.parse("Evil-Ads.com, pop.example.org\n\nTRACK.net")
        assertEquals(3, set.size)
        assertTrue(BlockedHosts.matches("sub.evil-ads.com", set))
        assertTrue(BlockedHosts.matches("POP.example.org", set))
        assertFalse(BlockedHosts.matches("notevil-ads.com", set))
        assertFalse(BlockedHosts.matches("good.com", set))
        assertFalse(BlockedHosts.matches(null, set))
    }
}
