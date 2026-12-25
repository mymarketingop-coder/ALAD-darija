# ALAD Direct : extension pour navigateur (ordinateur)

`sh extension/build.sh` crée les deux fichiers dans `extension/dist/`.

## Chrome, Edge, Brave, Opera
1. Décompressez `ALAD-Direct-chrome.zip` dans un dossier que vous gardez.
2. Ouvrez `chrome://extensions` (Edge : `edge://extensions`, Brave : `brave://extensions`, Opera : `opera://extensions`).
3. Activez le **Mode développeur**.
4. **Charger l'extension non empaquetée** (Edge : **Charger l'élément décompressé**), puis choisissez le dossier.

## Firefox
1. Ouvrez `about:debugging#/runtime/this-firefox`.
2. **Charger un module complémentaire temporaire**, puis choisissez `ALAD-Direct-firefox.zip`.

Firefox retire ce module à la fermeture. Pour une installation durable, il doit être signé sur addons.mozilla.org.

## Utilisation
Lancez la vidéo, cliquez sur l'icône ALAD Direct, enregistrez votre clé Gemini une fois, puis **Démarrer**.

## Téléphone Android (Edge Canary)
Chrome pour Android n'accepte aucune extension. `ALAD-Direct-mobile` est une version sans capture d'onglet, installée dans **Edge Canary** avec un fichier `.crx` :
1. Installez **Edge Canary** depuis le Play Store.
2. Paramètres → À propos de Microsoft Edge → touchez 7 fois le numéro de version.
3. Paramètres → Options pour les développeurs → **Extension install by crx** → choisissez `ALAD-Direct-mobile.crx`.
4. Ouvrez le site vidéo dans Edge, lancez la vidéo avec le son, puis menu → Extensions → ALAD Direct → **Démarrer**.

Le `.crx` se fabrique à partir de `dist/mobile` avec `chromium --pack-extension=dist/mobile`.
