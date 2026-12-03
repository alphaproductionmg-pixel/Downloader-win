'use strict';

const { test } = require('node:test');
const assert = require('node:assert');
const { isBlocked } = require('../src/main/adblock');

test('bloque les domaines publicitaires et traqueurs', () => {
  const blocked = [
    'https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js',
    'https://ad.doubleclick.net/n.gif?id=1',
    'https://securepubads.g.doubleclick.net/tag/js/gpt.js',
    'https://adservice.google.com/pagead/ads',
    'https://static.taboola.com/taboola.js',
    'https://widgets.outbrain.com/outbrain.js',
    'https://www.google-analytics.com/analytics.js',
    'https://connect.facebook.net/en_US/fbevents.js',
    'https://c.clarity.ms/tag.js',
    'http://popads.net/show?site=1',
    'https://cdn.adnxs.com/seg.js'
  ];
  for (const url of blocked) {
    assert.ok(isBlocked(url), `devrait bloquer : ${url}`);
  }
});

test('laisse passer les sites normaux', () => {
  const allowed = [
    'https://github.com/alphaproductionmg-pixel/Downloader-win',
    'https://www.google.com/search?q=telecharger',
    'https://example.com/page.html',
    'https://mydoubleclick.example.org/x', // contient « doubleclick » mais pas le domaine
    'https://doubleclick.net.evil.com/x', // suffixe trompeur
    'https://not-a-domain',
    'file:///android_asset/start.html',
    'https://media.example.org/video.mp4'
  ];
  for (const url of allowed) {
    assert.ok(!isBlocked(url), `devrait laisser passer : ${url}`);
  }
});

test('les sous-domaines sont bloqués avec leur domaine parent', () => {
  assert.ok(isBlocked('https://ad.doubleclick.net/n.gif'));
  assert.ok(isBlocked('https://googleads.g.doubleclick.net/pagead/ads'));
  assert.ok(isBlocked('https://adservice.google.com/pagead/ads'));
  assert.ok(!isBlocked('https://doubleclick.example.com/x'));
});
