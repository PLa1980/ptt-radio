#!/bin/sh
# Kokoaa julkaistavat tiedostot repon juureen (GitHub Pages). Ensin: npm ci
set -e
cd "$(dirname "$0")"
npx esbuild src/app.js --bundle --minify --format=iife --outfile=app.js --log-level=warning
cp src/index.html index.html
cp node_modules/livekit-client/dist/livekit-client.e2ee.worker.js e2ee.worker.js
cp node_modules/livekit-client/LICENSE LICENSE-livekit-client.txt
