#!/bin/sh
# Builds dist/ALAD-Direct-chrome.zip (Chrome, Edge, Brave, Opera) and dist/ALAD-Direct-firefox.zip
set -e
cd "$(dirname "$0")"
rm -rf dist && mkdir -p dist/chrome dist/firefox
cp -r common/* chrome/* dist/chrome/
cp -r common/* firefox/* dist/firefox/
(cd dist/chrome && zip -qr ../ALAD-Direct-chrome.zip .)
(cd dist/firefox && zip -qr ../ALAD-Direct-firefox.zip .)
