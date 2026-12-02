# ⬇ OpenDM — Gestionnaire de téléchargements illimité (Android + Windows)

**OpenDM** est un gestionnaire de téléchargements pour **Android et Windows**, inspiré
des fonctionnalités des grands gestionnaires du type 1DM+, mais **sans aucune de leurs
limites** : pas de publicité, pas de compte, pas de plafond de téléchargements simultanés,
pas de restriction de fichiers. Le tout est **original** : le code, l'interface et
les ressources ont été écrits de zéro (projet indépendant, sans affiliation avec 1DM+
ou tout autre produit tiers).

## 📱 Versions

| Plateforme | Technologie | Livrable CI |
|---|---|---|
| **Android** (8.0+, minSdk 26) | Kotlin natif + vues Material | `OpenDM-Android-x.y.z.apk` (signé) |
| **Windows** | Electron + moteur Node.js | `OpenDM-Setup-x.y.z.exe`, `OpenDM-Portable-x.y.z.exe` |

Les deux partagent la **même logique** : multi-segments, pause/reprise persistante,
concurrence illimitée, retries avec backoff, repli mono-connexion, navigateur intégré
(Android : WebView avec capture des téléchargements ; Windows : navigateur complet),
notifications et historique.

## ✨ Fonctionnalités

| | OpenDM |
|---|---|
| ⚡ **Téléchargement multi-segments** | Jusqu'à 32 connexions par fichier (8 par défaut), reprise automatique en cas de coupure |
| ♾️ **Concurrence illimitée** | « Simultanés = 0 » → **aucune limite** : lancez autant de téléchargements que vous voulez |
| 🌐 **Navigateur intégré** | Navigation complète + capture automatique des fichiers sur lesquels vous cliquez |
| 🚫 **Bloqueur de pubs & traqueurs** | Listes intégrées : réseaux publicitaires, pixels de suivi et pop-ups bloqués (Windows + Android) |
| 🔗 **Confirmation des liens extérieurs** | L'URL s'affiche avant l'ouverture : « Ouvrir » ou « Bloquer définitivement » (Android) |
| 🎬 **Détection de vidéos** | Indicateur sur les pages contenant des vidéos — cliquez pour lister et télécharger (Android) |
| 🔗 **Captureur de liens** | Bouton « Liens » (Windows) : récupère tous les liens d'une page, cochez et téléchargez **sans limite** |
| ⏸️ **Pause / Reprise** | L'état est conservé même après fermeture ou crash de l'application |
| 📋 **Presse-papiers** | Collez une URL ailleurs, OpenDM la détecte et propose de la télécharger |
| 📁 **Catégories automatiques** | Icônes par type : vidéo 🎬, audio 🎵, archives 📦, programmes 🖥️, documents 📄 |
| 🔔 **Notifications** | Fin de téléchargement / échec, en arrière-plan |
| 🚦 **Limitation de vitesse** | Optionnelle (0 = **illimitée**) |
| 🕒 **Historique** | Recherche, réouverture, retéléchargement |
| 📦 **Sans limite de fichier** | Taille, nombre de fichiers, type de fichier : aucune restriction |

## 📥 Téléchargement

L'**APK Android** et les binaires Windows (installateur **NSIS** et version **portable**)
sont générés automatiquement par GitHub Actions à chaque version :

→ **[Releases du projet](https://github.com/alphaproductionmg-pixel/Downloader-win/releases)**

- `OpenDM-Android-x.y.z.apk` — application Android signée (Android 8.0+)
- `OpenDM-Setup-x.y.z.exe` — installation classique Windows
- `OpenDM-Portable-x.y.z.exe` — version portable Windows, aucune installation

> La compilation est faite par le workflow [`.github/workflows/build.yml`](.github/workflows/build.yml)
> (tests, build Android sur runners Ubuntu, builds Windows sur runners Windows —
> chaque push et chaque tag `v*` déclenchent la construction).

## 🛠️ Compilation depuis les sources

### Android

Prérequis : JDK 17 + Gradle 8.9 (ou `gradle wrapper` pour générer le wrapper).

```bash
gradle -p android testDebugUnitTest   # tests unitaires du moteur
gradle -p android assembleDebug       # APK de debug
gradle -p android assembleRelease     # APK release signé (avec OPENDM_KEYSTORE…)
```

L'APK est produit dans `android/app/build/outputs/apk/`.

### Windows / web

Prérequis : [Node.js](https://nodejs.org) ≥ 20.

```bash
npm ci            # installe les dépendances (dont Electron)
npm test          # lance la suite de tests du moteur (15 tests)
npm start         # lance l'application en mode développement
npm run build:win # construit l'installateur + la version portable (Windows)
npm run pack:win  # variante : dossier exécutable sans installateur
```

Sur un poste Windows, `npm run build:win` produit dans `dist/` :

- `OpenDM-Setup-<version>.exe` — installateur NSIS
- `OpenDM-Portable-<version>.exe` — exécutable portable

## 🧪 Tests

Le moteur de téléchargement est testé des deux côtés avec un serveur HTTP local :

```bash
npm test                             # moteur web (Node, 15 tests)
gradle -p android testDebugUnitTest  # moteur Android (JVM, 5 tests)
```

Couverture : multi-segments, serveur sans Range, serveur menteur (repli automatique),
redirections, pause/reprise, annulation, concurrence plafonnée **et illimitée**,
persistance après redémarrage, validation d'URL.

## 🏗️ Architecture

```
android/                      # Application Android (Kotlin natif)
└── app/src/
    ├── main/java/…/engine/   # Moteur JVM pur : Fetcher, DownloadTask, Manager
    ├── main/java/…/ui/       # Fragments : Téléchargements, Navigateur, Historique, Réglages
    ├── main/java/…/service/  # Service de premier plan (notification de progression)
    └── test/java/…/engine/   # Tests unitaires du moteur (miroir des tests Node)

src/                          # Application Windows (Electron)
├── engine/                   # Moteur 100 % Node (testable sans Electron)
│   ├── task.js               # Tâche : probe HTTP, plan de segments, écriture, reprise
│   ├── manager.js            # File d'attente, concurrence, persistance, historique
│   ├── limiter.js            # Limitation de vitesse globale (seau de jetons)
│   └── util.js               # Noms de fichiers, en-têtes, URLs
├── main/                     # Processus principal Electron (fenêtre, IPC, capture web)
└── renderer/                 # Interface web (HTML/CSS/JS)

test/engine.test.js           # Tests d'intégration du moteur web (node:test)
.github/workflows/build.yml   # CI : tests + builds Android & Windows + releases
```

**Flux d'un téléchargement** (identique des deux côtés) : entrée utilisateur →
file d'attente illimitée/plafonnée → `probe` HTTP (HEAD puis plage 0-0) →
découpage en N segments → écriture aux offsets → progression → renommage final →
historique + notifications.

## ⚙️ Réglages

- **Dossier de téléchargement** — défaut : `Téléchargements/OpenDM` (Windows) ;
  sur Android, le dossier de téléchargements propre à l'application
- **Segments** : 1 à 32 par fichier
- **Simultanés** : 0 = illimité (défaut)
- **Limite de vitesse** : 0 ko/s = illimitée (défaut)
- **Tentatives** avant échec (backoff exponentiel)
- Presse-papiers, notifications, thème

## 📄 Licence

[MIT](LICENSE) — © alphaproductionmg-pixel.

**Avertissement** : OpenDM n'est ni affilié, ni sponsorisé, ni approuvé par les
éditeurs de 1DM+ ou de tout autre logiciel. Il s'agit d'une implémentation originale
de fonctionnalités génériques de gestionnaire de téléchargements.
