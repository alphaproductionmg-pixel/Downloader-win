'use strict';

// Bloqueur de pubs / traqueurs — navigateur intégré (partition opendm-browser).
// Liste statique, écrite à la main (aucun téléchargement externe).
// ⚠️ Garder en miroir avec android/.../util/AdBlock.kt (mêmes domaines).

// Hôtes exacts : bloquer un domaine parent bloquerait des sites légitimes
// (ex. google.com). On les cible donc à la racine.
const EXACT = new Set([
  'adservice.google.com',
  'pagead.google.com',
  'ads.yahoo.com',
  'adserver.yahoo.com',
  'analytics.tiktok.com',
  'ads.twitter.com',
  'ads.linkedin.com',
  'bat.bing.com'
]);

// Domaines bloqués (y compris tous les sous-domaines).
const DOMAINS = new Set([
  'aclktrkr.com',
  'adcash.com',
  'adcolony.com',
  'adform.net',
  'adnxs.com',
  'adroll.com',
  'adskeeper.com',
  'adsrvr.org',
  'adsterra.com',
  'adtech.com',
  'advertising.com',
  'adjust.com',
  'agkn.com',
  'amplitude.com',
  'amazon-adsystem.com',
  'applovin.com',
  'appsflyer.com',
  'assoc-amazon.com',
  'bidvertiser.com',
  'bluekai.com',
  'branch.io',
  'buysellads.com',
  'carbonads.com',
  'casalemedia.com',
  'chartboost.com',
  'clarity.ms',
  'clickadu.com',
  'cloudflareinsights.com',
  'connect.facebook.net',
  'contextweb.com',
  'crazyegg.com',
  'criteo.com',
  'criteo.net',
  'demdex.net',
  'doubleclick.net',
  'doubleverify.com',
  'exelator.com',
  'exoclick.com',
  'exosrv.com',
  'everesttech.net',
  'flurry.com',
  'fullstory.com',
  'google-analytics.com',
  'googleadservices.com',
  'googletagmanager.com',
  'googlesyndication.com',
  'googletagservices.com',
  'hilltopads.net',
  'hotjar.com',
  'inmobi.com',
  'ironsource.com',
  'juicyads.com',
  'krxd.net',
  'matomo.org',
  'media.net',
  'mgid.com',
  'mixpanel.com',
  'moat.com',
  'moatads.com',
  'mopub.com',
  'mouseflow.com',
  'openx.net',
  'optimizely.com',
  'outbrain.com',
  'plugrush.com',
  'popads.net',
  'popcash.net',
  'propellerads.com',
  'pubmatic.com',
  'quantcast.com',
  'quantserve.com',
  'revcontent.com',
  'rlcdn.com',
  'rubiconproject.com',
  'scorecardresearch.com',
  'segment.io',
  'serving-sys.com',
  'sharethis.com',
  'startappservice.com',
  'supersonicads.com',
  'taboola.com',
  'teads.tv',
  'trafficjunky.com',
  'unityads.unity3d.com',
  'vungle.com',
  'vwo.com',
  'yieldmanager.com',
  'yllix.com',
  'zedo.com'
]);

/** Renvoie true si l'hôte (ou un parent) appartient à la liste. */
function hostBlocked(host) {
  if (!host) return false;
  if (EXACT.has(host) || DOMAINS.has(host)) return true;
  // Remonte les labels : sub.doubleclick.net → doubleclick.net
  let i = host.indexOf('.');
  while (i !== -1) {
    const parent = host.slice(i + 1);
    if (DOMAINS.has(parent)) return true;
    i = host.indexOf('.', i + 1);
  }
  return false;
}

/** true si l'URL pointe vers un domaine publicitaire / traqueur. */
function isBlocked(rawUrl) {
  if (typeof rawUrl !== 'string') return false;
  let host;
  try {
    host = new URL(rawUrl).hostname.toLowerCase();
  } catch (_) {
    return false;
  }
  return hostBlocked(host);
}

module.exports = { isBlocked, hostBlocked, EXACT, DOMAINS };
