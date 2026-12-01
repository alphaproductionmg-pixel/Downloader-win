# ⬇ OpenDM — Gestionnaire de téléchargements illimité pour Windows

**OpenDM** est un gestionnaire de téléchargements pour Windows, inspiré des fonctionnalités
des grands gestionnaires du type 1DM+, mais **sans aucune de leurs limites** :
pas de publicité, pas de compte, pas de plafond de téléchargements simultanés,
pas de restriction de fichiers. Le tout est **original** : le code, l'interface et
les ressources ont été écrits de zéro (projet indépendant, sans affiliation avec 1DM+
ou tout autre produit tiers).

## ✨ Fonctionnalités

| | OpenDM |
|---|---|
| ⚡ **Téléchargement multi-segments** | Jusqu'à 32 connexions par fichier (8 par défaut), reprise automatique en cas de coupure |
| ♾️ **Concurrence illimitée** | « Simultanés = 0 » → **aucune limite** : lancez autant de téléchargements que vous voulez |
| 🌐 **Navigateur intégré** | Navigation complète + capture automatique des fichiers sur lesquels vous cliquez |
| 🔗 **Captureur de liens** | Bouton « Liens » : récupère tous les liens d'une page, cochez et téléchargez **sans limite** |
| ⏸️ **Pause / Reprise** | L'état est conservé même après fermeture ou crash de l'application |
| 📋 **Presse-papiers** | Collez une URL ailleurs, OpenDM la détecte et propose de la télécharger |
| 📁 **Catégories automatiques** | Icônes par type : vidéo 🎬, audio 🎵, archives 📦, programmes 🖥️, documents 📄 |
| 🔔 **Notifications** | Fin de téléchargement / échec, en arrière-plan |
| 🚦 **Limitation de vitesse** | Optionnelle (0 = **illimitée**) |
| 🕒 **Historique** | Recherche, réouverture, retéléchargement |
| 📦 **Sans limite de fichier** | Taille, nombre de fichiers, type de fichier : aucune restriction |

## 📥 Téléchargement

Les binaires Windows (installateur **NSIS** et version **portable**) sont générés
automatiquement par GitHub Actions à chaque version :

→ **[Releases du projet](https://github.com/alphaproductionmg-pixel/Downloader-win/releases)**

- `OpenDM-Setup-x.y.z.exe` — installation classique
- `OpenDM-Portable-x.y.z.exe` — version portable, aucune installation

> La compilation est faite par le workflow [`.github/workflows/build.yml`](.github/workflows/build.yml)
> sur les runners Windows de GitHub (chaque push et chaque tag `v*` déclenchent la construction).

## 🛠️ Compilation depuis les sources

Prérequis : [Node.js](https://nodejs.org) ≥ 20.

```bash
npm ci            # installe les dépendances (dont Electron)
npm test          # lance la suite de tests du moteur (14 tests)
npm start         # lance l'application en mode développement
npm run build:win # construit l'installateur + la version portable (Windows)
npm run pack:win  # variante : dossier exécutable sans installateur
```

Sur un poste Windows, `npm run build:win` produit dans `dist/` :

- `OpenDM-Setup-<version>.exe` — installateur NSIS
- `OpenDM-Portable-<version>.exe` — exécutable portable

## 🧪 Tests

Le moteur de téléchargement est testé de façon indépendante d'Electron
(Node pur) avec un serveur HTTP local :

```bash
npm test
```

Couverture : multi-segments, serveur sans Range, serveur menteur (repli automatique),
redirections, pause/reprise, annulation, concurrence plafonnée **et illimitée**,
persistance après redémarrage, validation d'URL.

## 🏗️ Architecture

```
src/
├── engine/            # Moteur 100 % Node (testable sans Electron)
│   ├── task.js        # Tâche : probe HTTP, plan de segments, écriture, reprise
│   ├── manager.js     # File d'attente, concurrence, persistance, historique
│   ├── limiter.js     # Limitation de vitesse globale (seau de jetons)
│   └── util.js        # Noms de fichiers, en-têtes, URLs
├── main/              # Processus principal Electron
│   ├── main.js        # Fenêtre, IPC, presse-papiers, notifications, capture web
│   └── preload.js     # Pont sûr renderer ↔ main (contextBridge)
└── renderer/          # Interface (HTML/CSS/JS pur, thème sombre/clair)
    ├── index.html
    ├── styles.css
    ├── app.js
    └── start.html     # Page d'accueil du navigateur intégré
test/
└── engine.test.js     # Tests d'intégration du moteur (node:test)
```

**Flux d'un téléchargement** : `renderer` → IPC → `DownloadManager.add()` →
`DownloadTask` (HEAD/GET de sondage → découpage en N segments → écriture `pwrite`
aux offsets → progression → renommage final) → historique + notifications.

## ⚙️ Réglages

- **Dossier de téléchargement** — défaut : `Téléchargements/OpenDM`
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
