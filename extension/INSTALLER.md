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
