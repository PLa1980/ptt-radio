# ptt-radio

Harrastekäyttöön tehty push-to-talk-"radio" selaimessa (wifi/mobiiliverkko), Android ja iPhone.
Ääni kulkee LiveKit Cloudin kautta päästä päähän -salattuna.

Osoite: https://pla1980.github.io/ptt-radio/

## Liittyminen
1. Palvelimen osoite: LiveKit-projektin Websocket URL (`wss://….livekit.cloud`).
2. Token: oma jokaiselle puhelimelle (LiveKit Cloud → Settings → API keys → Generate token), sama huone.
3. Salauslause: sama kaikilla, vähintään 12 merkkiä.

Android + INVISIO V50: rastita "V50 / ulkoinen PTT (mikin taso)" ja säädä kynnys tarvittaessa.

Älä tallenna tähän repoon API Secretiä, tokeneita tai salauslausetta.

## Rajoitukset
Sivun pitää olla auki ja näytön päällä. V50-tilaa ei ole vielä testattu selaimessa.

## Kehitys
Lähdekoodi on kansiossa `src/`. Julkaistavat tiedostot kootaan komennolla `npm ci && sh build.sh`.

## Android-appi (kansio `android/`)
V50:n tangentti ohjaa lähetystä mikin tason perusteella (auki yli 42 dB, kiinni alle 33 dB), vain kun kuuloke on kytketty.
Toimii myös näyttö lukittuna taustapalvelun avulla; poistu kanavalta Poistu-napilla. Kääntäminen: `cd android && gradle assembleDebug`.
