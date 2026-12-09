# VR Mods Hub languages

The default language is **English**, whatever the Quest language is. **Settings → App language** offers English, Українська, Русский, Deutsch, Español, Français, Italiano, Polski, Português (Brazilian), Nederlands, Čeština and Svenska.

The choice applies at once and is stored in the app's private settings as `ui/language`. The browser preview stores it separately in localStorage. The system language does not change; the installer, the file picker and other Horizon OS windows use the system language.

Every language covers the library and game cards, data requirements, downloads/resume/history, signer conflicts, personal key import, signed `.vrmod` update preparation, help and errors, Wireless debugging pairing, CPU/GPU game profiles, migration from the old RDR helper and the Hub's own Android notifications. Game titles are not translated. GitHub release notes are shown in the author's language and marked as the original.

`app/src/main/assets/i18n-source.json` holds the keys and the English reference text. Translations are split across files:

| File | Languages |
| --- | --- |
| `locales-east.json` | Українська, Русский |
| `locales-west.json` | Deutsch, Español, Français |
| `locales-south.json` | Italiano, Polski, Português |
| `locales-north.json` | Nederlands, Čeština, Svenska |

After editing, run:

```powershell
node tools/merge-locales.mjs
```

The script checks every language, the exact key set, non-empty values and matching placeholders (`{0}`, `{version}`, `{profile}`, `{transport}` and others), then writes `locales.json`. At runtime English is the fallback text, but a missing translation fails the dictionary check.

`i18n.js` translates static and dynamic text nodes (never HTML) from the translations, keeps the source text between switches and leaves author notes unchanged. The backend returns separate message keys and parameters. `LocaleText.java` reads the same dictionary for Android notifications. A state update does not reload the WebView.

## RDR1 game build and Hub self-update keys

These keys cover the RDR1 game build and the Hub self-update (506 keys in total):

- `game.*`: the job error keys of `docs/GAME-BUILD-PACK.md` section 12. `CoreMessages.java` holds their English fallback, and `docs/core-message-keys.json` lists them.
- `rdr.*`: the RDR1 card, the typed confirmation, the job steps, waits and actions.
- `hub.*`: the Hub self-update banner.
- `notification.gameTitle`, `notification.gameResume`, `notification.selfUpdatedTitle`, `notification.selfUpdatedBody`, `personal.passwordNeeded`.

English, Russian and Ukrainian are translated. The other nine languages (de, es, fr, it, pl, pt, nl, cs, sv) carry the English text for these keys until they are translated, so `node tools/merge-locales.mjs` passes (12 languages × 506 keys). The typed confirmation phrases `REINSTALL` and `NO SAVES` are ASCII in every language, so any headset keyboard can type them.
