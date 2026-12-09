# Authoring authenticated `.vrmod` update packs

The publisher compares a known installed **base APK** with an updated base APK and packages only changed mod-owned entries. Retail engines, original game DEX and assets are never bundled wholesale. It requires unchanged package/versionCode/manifest and known engine profiles. The current format updates existing monolithic/base-contained mods; an engine living in a separate split is explicitly rejected by the publisher. Ordinary complete APK updates remain a separate path.

## Initialize the author authority once

```powershell
node tools/init-mod-authority.mjs
```

This creates RSA-3072 private key `.local/mod-authority.pem` and appends its public SPKI key to `app/src/main/assets/mod-authorities.json`. The private file is under the ignored `.local` directory and must stay out of APKs, source ZIPs, logs and releases. Rebuild the hub with the public trust file before distributing packs. The initializer refuses to replace an existing private key or duplicate key ID. Options `--key PATH --trust PATH --id ID` select separate fixture or production paths.

The author key authenticates payloads. It is **not** a game's personal APK signing key. Users import their original personal key separately, and the app checks it against the installed package's active certificate. Do not ship an APK private key to all users.

## Build a pack

Produce the updated APK using the relevant source-kit builder, retaining the existing manifest, retail versionCode, loader DEX filename and compatible startup integration. The original base APK and updated APK must contain the native engine/mod libraries. Then:

```powershell
node tools/create-mod-pack.mjs --base C:/inputs/base.apk --updated C:/inputs/updated.apk --mod san-andreas --version 0.3.2 --out C:/releases/SAVR-0.3.2.vrmod
```

Required options: `--base`, `--updated`, `--mod` (`vice-city`, `san-andreas`, `rdr1`), `--version`, `--out`.

Optional: `--key`, `--trust`, `--key-id`, `--build-id`, `--sequence`. Sequence defaults to `Date.now()` and must be a positive safe integer. The build ID is a SHA-256 string: RDR uses its embedded source build ID; other mods default to the hash of the changed path/hash list. The output path must not already exist. Do not reuse a sequence for a different release.

The tool verifies the private authority matches exactly one key in the selected public trust file. It signs exact manifest bytes with RSA-SHA256. It does not upload or publish anything, read personal signing keys, change a source APK, or contact a headset.

Current ownership rules:

| Mod | Allowed changed entries |
| --- | --- |
| Vice City | Existing DEX containing `Lcom/miamivr/quest/SaveProvider;`; ARM64 `libmiamivr.so`, `libopenxr_loader.so`, `libc++_shared.so`; names under `assets/miamivr/` |
| San Andreas | Existing DEX containing `Lcom/savr/SavrApplication;`; ARM64 `libsavr.so`, `libopenxr_loader.so`; the eight known `assets/savr_defaults/vr_*.ini` files |
| RDR | Existing DEX containing `Lorg/rdrvr/bootstrap/RdrVrApplication;`; ARM64 `librdrvr.so`, `libVkLayer_RDR2_raw_worker28.so`, `libopenxr_loader.so`; `assets/rdrvr/build.json`; the four source-kit license files under `assets/licenses/` |

A loader DEX must be unique and keep its filename. The publisher rejects removal or change of any other nonsignature entry. Changed original engine code, original game DEX or manifest requires a different audited migration; it is not silently included. Vice City releases normally increase Android versionCode, so this entry-patch mode covers code-only updates with the same manifest; normal complete newer APKs use the hub's full APK update route. It does not downgrade the new APK manifest to force compatibility.

Both RDR store package names are supported independently of engine variant. Existing APK signing entries/source stamp are ignored during comparison; they are regenerated when the hub signs the output with the user's key.

## Exact wire format, schema 1

ZIP entries are `manifest.json`, binary `manifest.sig`, and the payload entries referenced by `entries[].source`. Names are unique and normalized forward-slash relative paths. No executable script is present.

```json
{
  "schemaVersion": 1,
  "keyId": "author-key-id",
  "modId": "san-andreas",
  "packageName": "com.rockstargames.gtasa",
  "version": "0.3.2",
  "buildId": "<64 lowercase hexadecimal characters>",
  "sequence": 1793376000000,
  "baseVersionCode": 4234641,
  "abi": "arm64-v8a",
  "engineSha256": "<verified original engine hash>",
  "checks": [
    {"path": "AndroidManifest.xml", "sha256": "<unchanged hash>", "size": 1234},
    {"path": "lib/arm64-v8a/libGame.so", "sha256": "<unchanged engine hash>", "size": 123456}
  ],
  "entries": [
    {
      "path": "lib/arm64-v8a/libsavr.so",
      "source": "files/0000.bin",
      "beforeSha256": "<accepted installed entry hash>",
      "sha256": "<new payload hash>",
      "size": 12345
    }
  ]
}
```

Example hashes/sizes are placeholders, never usable pins. `beforeSha256` is `absent` only for a newly added entry. The current publisher emits one exact previous hash, with no wildcard. `checks` includes unchanged AndroidManifest.xml, engine, all unchanged DEX and unchanged mod-owned entries. They protect compatibility without distributing their contents. Every changed entry has a precondition and postcondition hash. Manifest signing covers the complete `checks` and `entries` lists.

The updated APK may contain `assets/vrmods-hub/revision.json` from an earlier personal update; comparison ignores it because the runtime writes fresh revision metadata after authenticating and applying the pack. Its contract is:

```json
{
  "schemaVersion": 1,
  "modId": "san-andreas",
  "packageName": "com.rockstargames.gtasa",
  "baseVersionCode": 4234641,
  "modVersion": "0.3.2",
  "buildId": "<64 lowercase hexadecimal characters>",
  "sequence": 1793376000000,
  "engineSha256": "<optional verified engine hash>"
}
```

`ModRevisionReader` prefers this metadata, checks its identity against the installed package and keeps the retail `appVersion` separate. Existing RDR builds fall back to `assets/rdrvr/build.json`. Metadata is descriptive; it cannot itself authenticate a new pack or authorize downgrades.

## Limits and fixtures

The host reader supports ZIP32 APKs below 4 GiB, at most 50,000 entries, a 64 MiB central directory, standard stored/deflated entries and CRC/hash validation. It refuses encrypted, duplicate, traversing, overlapping, truncated or header-inconsistent entries. The expanded pack including manifest/signature is limited to 256 MiB, with at most 64 changed entries and 128 checks. Unchanged engines are hashed as streams. Replacing mod payloads does not expose an on-device dynamic-code loader.

```powershell
node tests/mod-pack.test.mjs
```

The host suite creates synthetic fixture-only archives and temporary keys under `work/`. It verifies RSA manifest signatures and tamper rejection, exact payload/precondition hashes, mandatory unchanged-code checks, forbidden changes, identity mismatch, malformed ZIP/path rejection and refusal to overwrite the authority. It does not modify games or a headset.

For the device smoke fixture only, add `--test-fixture --mod smoke-fixture`. That flag accepts only package `org.vrmods.hub.fixture` and changed `assets/rdrvr/build.json`. It cannot bypass ownership/profile checks for any real game. An updated fixture must preserve the base APK's AndroidManifest.xml exactly; changing `versionName` alone is still a manifest change and is rejected.

No game update pack is claimed to be published or tested on-device merely because these host fixture checks pass. Real payload acceptance requires an exact source/engine build, a matching user signing key, output signature/alignment checks and an explicitly coordinated game test.

## Schema 2: RDR1 game-build packs

The format contract is [GAME-BUILD-PACK.md](GAME-BUILD-PACK.md); this section only explains the signing step. A schema-2 pack does not patch an installed personal build. It carries the RDR VR payload (gamecode holes instead of Rockstar bytes), a description of the stock entries the Hub keeps (`files/game-content.json`), and manifest deltas. The Hub then rebuilds the full APK set on the headset and signs it with the headset's own key.

1. The source kit writes an unsigned recipe: `make-hub-payload.py --out D` produces `D/recipe/manifest.json` (canonical JSON, without `keyId` and `sequence`) and `D/recipe/files/*`.
2. Sign it with the author authority:

```powershell
node tools/create-mod-pack.mjs --recipe hub-payload/0.3.0/recipe --out hub-payload/0.3.0/release
```

Options: `--key` (default `.local/mod-authority.pem`), `--trust` (default `app/src/main/assets/mod-authorities.json`), `--key-id`, `--sequence` (default `Date.now()`, a positive safe integer; never reuse one). The `--base`, `--updated`, `--mod`, `--version` and `--build-id` options are refused in this mode.

The signer re-validates every section 2.2 rule before signing: exact field set, rdr1 payload paths only, `.so` stored and everything else deflated, every `files/*` referenced exactly once with the declared SHA-256 and size (the holed source hash for fill entries), `build.json` agreeing with the manifest, and the `game-content.json` cross-checks (split set, STORED engine entry, no payload path listed). Netflix (`com.netflix.NGP.Kamo`) is refused. It then adds `keyId` and `sequence`, writes canonical bytes, signs them with RSA-SHA256 and writes `OUTDIR/VRMods-rdr1-<version>-<packageName>-<engineVariant>.vrmod`. It refuses to overwrite an existing file. The version must match `^[0-9][A-Za-z0-9._-]{0,63}$` (no `+`), because it is part of the asset name.

The Hub reads the same pack with `org.vrmods.hub.build.RecipePack`, which repeats these checks after verifying the signature over the raw manifest bytes. `PersonalFeed` picks the single release asset whose suffix matches the installed package and engine variant; the GitHub `digest` is required.

Publishing stays manual: upload the `.vrmod` to the `v<version>` release yourself. No tool publishes it.

`node tests/mod-pack.test.mjs` also covers recipe signing and its refusals. When a JDK is found (`JAVA_HOME`), it compiles `build/Json`, `build/RecipePack`, `personal/ModAuthority` and `tests/build/RecipePackTest.java` and verifies the Node-signed pack with the Java validator. The Java suites `tests/build/JsonTest.java` and `tests/build/RecipePackTest.java` run on their own as well.
