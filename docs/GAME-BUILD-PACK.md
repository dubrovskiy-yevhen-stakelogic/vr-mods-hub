# Game-build packs (`.vrmod` schema 2) and RDR1 jobs

This is the format and behaviour contract for RDR1 game-build packs and the Hub's on-headset build job. If code and this file disagree, fix one of them; do not add a second format.

Reference values (stock game and kit 0.2.0 output):

| Item | Value |
|---|---|
| package / versionCode | `com.rockstargames.rdr` / `63226194` |
| splits | `data0 data1 game0 game1 game2 game3` (files `split_<name>.apk`) |
| engine | `lib/arm64-v8a/librdr.so` in base.apk, STORED, 1323108640 bytes, CRC32 `806ae375`, SHA-256 `3f80845edec32a663c42a8570e3131446813e695076c4bc96e2142c190bc22f3` |
| stock signer cert SHA-256 | `a54b28d5675941c1d39d6937b4f8e4c69966dede417aca2785bd8dc840c8d1d8` |
| stock `AndroidManifest.xml` | 14160 bytes, SHA-256 `33200f8c5a81f3ae43904f9acf708291d09c82cc308a2ce58304868beb85272f` |
| 0.1.0 = 0.2.0 modded manifest | 17712 bytes, SHA-256 `d221bdc62d0bcc04e2071ddfd73f116531dce819176822d7a3c74d1f41fcdac8` |
| mod entries in 0.2.0 base | `classes4.dex`, `lib/arm64-v8a/{librdrvr,libVkLayer_RDR2_raw_worker28,libopenxr_loader}.so`, `assets/rdrvr/build.json`, `assets/licenses/{OpenXR-LICENSE,MiamiVR-Quest-LICENSE,UltimateXR-LICENSE,NVIDIA-FXAA-3.11}.txt` |
| Hub dev/release cert SHA-256 | `117bfbe93153f9ac5504534764dee440a3080b5930bc80f02ad9f6e44928f802` |

Netflix (`com.netflix.NGP.Kamo`, engine `0f288e2f…`, variant-2) has no payload and is refused everywhere (kit tool, pack validator, Hub UI).

---

## 1. Container

A `.vrmod` schema 2 is a ZIP (stored or deflated members, no encryption, no ZIP64) with exactly:

- `manifest.json` — canonical JSON (section 2), at most 128 KiB.
- `manifest.sig` — RSA-SHA256 (PKCS#1 v1.5) over the exact bytes of `manifest.json`, by the authority key `keyId` in `app/src/main/assets/mod-authorities.json` (RSA-3072, same authority as schema 1). At most 8192 bytes.
- `files/<name>` with `<name>` matching `[A-Za-z0-9._-]{1,64}`. Every `files/*` member is referenced exactly once by one `source` field in the manifest, and every `source` exists. No other members.

Limits: at most 128 members; sum of uncompressed member sizes at most 256 MiB; asset download at most 256 MiB (PersonalFeed `MAX_PACK_BYTES`).

File naming used by the kit tool (not a validator rule): `files/0000.bin`.. in entry order, `files/game-content.json`, `files/manifest-<fromSha256[0:8]>.delta`, `files/<NNNN>.fill.json` for the entry `NNNN`.

Validator order (`build/RecipePack`, pure Java):
1. Member limits and names (as above).
2. Signature over the raw `manifest.json` bytes with the key whose `id == keyId`. Unknown key → `game.untrustedPack`.
3. Parse with `build/Json` (duplicate keys rejected) and require `Json.canonical(parsed)` to equal the raw bytes. Otherwise `game.invalidPack`.
4. Strict field validation (section 2). Unknown fields at any level → `game.invalidPack`.
5. Identity against the catalog target and the device (section 2.3).
6. Each `files/*` is checked against its `sha256` and `size` while it is read.

## 2. `manifest.json`

### 2.1 Canonical JSON (all JSON files inside a pack)

- UTF-8 with no BOM. Every string contains only printable ASCII `0x20..0x7E`. Inside strings, only `\"` and `\\` are escaped.
- Values: object, array, string, integer in `0..9007199254740991` (no sign, no fraction, no exponent, no leading zeros), `true`, `false`. `null` is not used.
- Object keys are unique and sorted by byte order (ascending), recursively. No insignificant whitespace.
- The file ends with exactly one `\n`.
- Node writer = recursive key sort + `JSON.stringify` + `"\n"`. This produces the same bytes under the restrictions above.
- The Java writer is `org.vrmods.hub.build.Json.canonical(Object)`. Hex strings are always lowercase.

### 2.2 Fields

All fields are required unless marked optional. `hex64` = 64 lowercase hex characters. `path` = a schema-1 `safePath`: relative, `/`-separated, no `.`/`..` segment, no `\`, `:` or control characters.

| Field | Type / rule |
|---|---|
| `schemaVersion` | `2` |
| `kind` | `"game-build"` |
| `keyId` | authority id string. Added by the signer, not the kit. |
| `sequence` | integer ≥ 1. Added by the signer (`--sequence`, default `Date.now()`). |
| `modId` | `"rdr1"` |
| `version` | `^[0-9][A-Za-z0-9._-]{0,63}$`. Same as kit `MOD_VERSION`. No `+`, because it is part of the asset name. |
| `buildId` | hex64, the kit `source_build_id` |
| `minHubVersionCode` | integer ≥ 1. The kit default is `100` (Hub 0.1.0, the first public Hub). It must never exceed the versionCode of a released Hub, or every released Hub refuses the pack with `game.hubTooOld`. |
| `packageName` | `"com.rockstargames.rdr"` (the only accepted value in 0.3.x) |
| `baseVersionCode` | integer, here `63226194` |
| `abi` | `"arm64-v8a"` |
| `engineVariant` | `^variant-[0-9]{1,3}$`, here `"variant-1"` |
| `engine` | `{"path": path, "sha256": hex64, "size": int}`. Here `lib/arm64-v8a/librdr.so`. It must be STORED in the input base. |
| `stockSignerSha256` | array of 1..4 hex64 |
| `splits` | array of 0..15 unique split names `^[A-Za-z0-9_]{1,32}$`, sorted. This is exactly the expected installed split set. |
| `gameContent` | `{"source": "files/…", "sha256": hex64, "size": int ≤ 4 MiB}`. See section 3. |
| `manifest` | `{"sha256": hex64, "size": int ≤ 1 MiB, "acceptInstalled": [hex64 …] (0..16, sorted), "deltas": [delta …] (0..16, sorted by fromSha256)}` |
| delta | `{"fromSha256": hex64, "source": "files/…", "sha256": hex64 (of the delta file), "size": int ≤ 1 MiB}` |
| `entries` | array of 1..64 entry objects, in output order, unique `path` |
| entry | `{"path", "source", "sha256", "size", "method", "sourceSha256"?, "fill"?}` |

Entry rules:
- `path` must match the rdr1 ownership profile and must be one of:
  - `lib/arm64-v8a/librdrvr.so`, `lib/arm64-v8a/libVkLayer_RDR2_raw_worker28.so`, `lib/arm64-v8a/libopenxr_loader.so`;
  - `classes4.dex` (variant-1 loader; the stock base has `classes`, `classes2` and `classes3`);
  - `assets/rdrvr/<safe path>`;
  - `assets/licenses/<name>.txt`.
- `path` is never `AndroidManifest.xml`, never `assets/vrmods-hub/revision.json`, and never a name listed in `game-content.json`. Entries only add files.
- `path` never starts with `assets/rdrvr/save-import/`: that prefix is reserved for the saves the Hub adds in flow c1 (section 14). `RecipePack`, `SetBuilder` and `create-mod-pack.mjs` refuse it (`game.invalidPack`).
- `sha256` and `size` (1..256 MiB) describe the FINAL uncompressed bytes in the output APK.
- `method` is `"stored"` for every `.so` (page-aligned 16 KiB by `ApkSigning`), otherwise `"deflated"`.
- Without `fill`, the `source` bytes are the final bytes: `sha256(source) == sha256`.
- With `fill`:
  - `sourceSha256` is the sha of the holed source, and the source size equals `size`;
  - `fill` = `{"source": "files/…", "sha256": hex64, "size": int ≤ 4 MiB}` (section 5).
  - A fill may appear on any entry. The layer `.so` also embeds gamecode.
- `assets/rdrvr/build.json` must agree with the manifest: `package == packageName`, `versionCode == baseVersionCode`, `modVersion == version`, `buildId == buildId`, `engineSha256 == engine.sha256`.
- `assets/rdrvr/build.json` may carry `features` (optional): an array of at most 16 distinct strings `^[a-z0-9-]{1,40}$`; another shape is `game.invalidPack`. Known features (section 14): `apk-save-import-1` (the mod imports `assets/rdrvr/save-import/*` from its base at the first start) and `documents-saves-1` (the mod writes `Documents/RDR1VR/saves`). `RecipePack.Manifest.saveImport` is true when `apk-save-import-1` is present.

### 2.3 Identity checks on device

- `minHubVersionCode` must be ≤ own versionCode. Otherwise `game.hubTooOld`.
- `packageName`, `baseVersionCode`, `engineVariant` and `engine` must equal the catalog `gameBuild` target (section 7) and the installed package.
- `sequence`: if the installed base has `assets/vrmods-hub/revision.json` for `rdr1`, the pack sequence must be greater. Equal sequence with equal `buildId` → "already installed"; anything else → `game.rollback`. Kit builds without revision.json skip this check.

### 2.4 Recipe directory (kit output, unsigned)

`make-hub-payload.py --out D` writes:
- `D/recipe/manifest.json`: canonical, without `keyId` and `sequence`;
- `D/recipe/files/*`;
- `D/report.json`: self-check results, not shipped.

`node tools/create-mod-pack.mjs --recipe D/recipe --out OUTDIR [--key] [--trust] [--key-id] [--sequence]`:
- adds `keyId` and `sequence`;
- re-validates everything in section 2.2;
- writes the canonical bytes and signs them;
- writes `OUTDIR/<asset name>` (section 6). It refuses an existing output.


## 3. `files/game-content.json`

This file describes every stock entry the rebuild keeps, without its bytes.

```json
{"apks":[{"drop":["META-INF/CERT.RSA","META-INF/CERT.SF","META-INF/MANIFEST.MF"],
          "entries":[{"crc32":"806ae375","csize":1323108640,"method":0,"name":"lib/arm64-v8a/librdr.so","rawSha256":"…","size":1323108640}, …],
          "split":"base"},
         {"drop":[…,"stamp-cert-sha256"],"entries":[…],"split":"data0"}, …],
 "baseVersionCode":63226194,"formatVersion":1,"packageName":"com.rockstargames.rdr"}
```

Fields:
- `apks`: 1..16 items, sorted by `split`; `"base"` sorts first among these names. `split` is `"base"` or a split name. The set of non-base splits must equal manifest `splits`.
- `entries`: in stock central-directory order; at most 50,000 per APK and 100,000 in total.
  - `method`: 0 (stored) or 8 (deflated).
  - `crc32`: 8 hex characters.
  - `csize` and `size`: compressed and uncompressed size; ZIP32.
  - `rawSha256`: SHA-256 of the `csize` data bytes exactly as stored, without the local header. For stored entries this is the content hash.
- The base `entries` never list `AndroidManifest.xml`; section 4 handles it. Each split lists its own `AndroidManifest.xml` as a normal kept entry.
- `drop`: stock names that are removed: v1 signature files and `stamp-cert-sha256`.

Cross-check: the base entry `engine.path` must exist with `method` 0, `size == engine.size` and `rawSha256 == engine.sha256`.

Input classification during a rebuild (`ApkRewriter`). Every member of an input APK must be exactly one of:
1. listed in `entries`: copied RAW (the compressed bytes are not re-encoded), with `rawSha256`, CRC and sizes verified while streaming;
2. in `drop`, or matching `^META-INF/[^/]+\.(SF|RSA|DSA|EC|MF)$` or `stamp-cert-sha256`: skipped;
3. base only, `AndroidManifest.xml`: handled by section 4;
4. base only, a rdr1 ownership-profile path or `assets/vrmods-hub/revision.json`: skipped, because it is replaced by the payload (this also drops saves an earlier Hub build packed into `assets/rdrvr/save-import/`);
5. anything else → `game.unsupportedInstall`.

Every `entries` item must be present in the input; otherwise `game.contentMismatch`.

Output base order:
1. `AndroidManifest.xml` (deflated);
2. the kept entries in `entries` order;
3. payload `entries` in manifest order;
3b. flow c1 only: the Hub's save imports (section 14.2), `assets/rdrvr/save-import/*` sorted by path, deflated (constant DOS time, no extra field, `Deflater.DEFAULT_COMPRESSION`, so the same saves give the same bytes);
4. `assets/vrmods-hub/revision.json` (deflated, canonical JSON, schema-1 revision contract with `engineSha256`).

Each output split is its kept entries in order. All outputs are signed by `build/ApkSigning`: v2 + v3, no v1, no v4, 16 KiB library alignment, one signer (same parameters as ModPack). After signing, `ApkVerifier` must pass and the signer must equal the job key.

## 4. Manifest selection and delta format

Let `M` be the input base `AndroidManifest.xml` (stock or installed modded):

| Condition | Output manifest |
|---|---|
| `sha256(M) == manifest.sha256` | `M` |
| `sha256(M)` in `acceptInstalled` | `M` (known compatible modded manifest) |
| a delta has `fromSha256 == sha256(M)` | apply the delta; the result must hash to `manifest.sha256` and have size `manifest.size` |
| otherwise | `game.unsupportedInstall` (the UI points to the PC kit) |

Delta file `files/*.delta`, little-endian, version 1:

```
offset size  field
0      4     magic "VRMD" (56 52 4D 44)
4      1     version = 1
5      3     reserved = 0
8      4     fromSize   (u32)
12     4     toSize     (u32, ≤ 1 MiB)
16     32    fromSha256 (raw bytes; must equal the manifest's delta.fromSha256)
48     32    toSha256   (raw bytes; must equal manifest.sha256)
80     4     opCount    (u32, 1..65536)
84     ...   ops
  COPY: u8 tag=0x01, u32 srcOffset, u32 length      (length ≥ 1, srcOffset+length ≤ fromSize)
  ADD:  u8 tag=0x02, u32 length, length bytes       (length ≥ 1)
```

Rules:
- The sum of op lengths equals `toSize`, and the file ends exactly after the last op.
- Apply: check `sha256(M) == fromSha256` and `len(M) == fromSize`, run the ops in order into a buffer of `toSize`, then check `toSha256`.
- The encoder (kit) must be deterministic. Its algorithm is free. The kit verifies every delta by applying it.

## 5. Gamecode fill map

### 5.1 Format

`files/NNNN.fill.json` (canonical JSON):

```json
{"engine":{"path":"lib/arm64-v8a/librdr.so","sha256":"3f80…22f3","size":1323108640},
 "formatVersion":1,
 "ranges":[{"dst":[1234560],"id":"CutsceneShadowCam_188c85c_16_8d","length":16,"sha256":"9c9d…e285","vaddr":25741404}, …],
 "target":{"holedSha256":"…","path":"lib/arm64-v8a/librdrvr.so","sha256":"…","size":74449352}}
```

Rules:
- `engine` equals the manifest `engine`.
- `target.path`, `size`, `holedSha256` and `sha256` equal the owning entry's `path`, `size`, `sourceSha256` and `sha256`.
- `ranges`: 1..4096 items, sorted by `dst[0]`.
  - `id`: the ranges.json id, `[A-Za-z0-9_]{1,128}`.
  - `vaddr`: an integer (ranges.json stores it as a hex string).
  - `length`: 1..65536.
  - `sha256`: the ranges.json hash of the engine bytes.
  - `dst`: 1..16 sorted file offsets in the target.
- The intervals `[dst, dst+length)` lie inside the target and do not overlap. Total filled bytes are at most 1 MiB.
- Ranges with no occurrence in this target are omitted.

### 5.2 How the device reads the engine (`ElfSegments` + `GamecodeFill`, a Java port of `gamecode.py` `load_segments` / `read_range`)

1. Open the INPUT base APK: the stock base, or the installed base from `ApplicationInfo.sourceDir`. The installed APK files are world-readable. Never use `nativeLibraryDir`.
2. Find `engine.path` in the central directory. It must be method STORED with `size == engine.size`.
3. Read the LOCAL file header at its offset. Data starts at `localOffset + 30 + nameLen + extraLen`, taken from the local header, not the central one. All later engine offsets are relative to this start.
4. ELF64 header:
   - bytes 0..3 = `7F 45 4C 46`, `[4] = 2` (64-bit), `[5] = 1` (little-endian);
   - `e_machine` (u16 @0x12) = 183 (AArch64);
   - `e_phoff` u64 @0x20, `e_phentsize` u16 @0x36 = 56, `e_phnum` u16 @0x38 in 1..64.
5. Program header `i` at `e_phoff + 56*i`:
   - `p_type` u32 @+0, `p_offset` u64 @+8, `p_vaddr` u64 @+16, `p_filesz` u64 @+32.
   - Keep `p_type == 1` (PT_LOAD) with `p_filesz > 0`, in table order.
6. For each range, take the FIRST kept segment with `p_vaddr ≤ vaddr` and `vaddr + length ≤ p_vaddr + p_filesz`. None → `game.engineMismatch`.
   - File offset = `p_offset + (vaddr - p_vaddr)`; it must satisfy `offset + length ≤ engine.size`.
7. Read `length` bytes and require `sha256 == range.sha256`. Otherwise `game.engineMismatch`.
8. Fill:
   - check `sha256(source) == target.holedSha256`;
   - write the range bytes at every `dst`;
   - require the result `sha256 == target.sha256`. Otherwise `game.fillMismatch`.

Engine identity is also proved by the stream check of the engine entry against `rawSha256` (section 3). The final target hash is the real guarantee of a bit-identical result.

### 5.3 Kit side (informative but binding for determinism)

- Marker pattern of a range = the first `length` bytes of `SHA256("rdrvr-gamecode-marker\0" + id + "\0" + u32le(k))` for k = 0,1,…, concatenated. The marker build renders it with the range's own `render()` width and style.
- `dst` = every occurrence of the full marker pattern in the marker build of that target.
- The tool STOPS if any of these hold:
  - the marker build and the real build differ outside the union of `dst` intervals;
  - at any `dst`, the real build does not hold the real range bytes;
  - `fill(marker build) != real build`.
- Shipped: the marker build (holed) plus the map. No Rockstar bytes ship.

## 6. Release asset naming

RDR payload (published manually):
- Repo `dubrovskiy-yevhen-stakelogic/rdr1-quest` (the catalog `rdr1.repo`), tag `v<version>`.
- Asset: `VRMods-rdr1-<version>-<packageName>-<engineVariant>.vrmod`, e.g. `VRMods-rdr1-0.3.0-com.rockstargames.rdr-variant-1.vrmod`.
- Hub selection (PersonalFeed):
  - name starts with `VRMods-rdr1-` and ends with `-<installed package>-<installed variant>.vrmod`;
  - the middle is the version and must match the version regex;
  - exactly one match per release, otherwise `game.invalidPack`;
  - the GitHub `digest` `sha256:<hex64>` is required;
  - `0 < size ≤ 256 MiB`;
  - after download, the manifest `version` must equal the name's version.
- The existing schema-1 glob `VRMods-<id>-*.vrmod` still matches. Schema-1 packs for other mods are unchanged.

Hub self-update:
- Repo `dubrovskiy-yevhen-stakelogic/vr-mods-hub`. Tag `vX.Y.Z`; one asset `VR-Mods-Hub-X.Y.Z.apk`.
- X, Y and Z are decimal without leading zeros; Y and Z ≤ 99. Stable channel only: no pre-release labels.
- versionCode = `X*10000 + Y*100 + Z` (0.3.0 = 300).
- The asset version must equal the tag version.
- After download: package `org.vrmods.hub`; versionName == `X.Y.Z`; versionCode == formula and > own; signer == pinned cert or a v3-lineage successor (existing rotation check).

## 7. Catalog additions (`app/src/main/assets/catalog.json`)

Top level, next to `mods`:

```json
"hub": {
  "packageName": "org.vrmods.hub",
  "repo": "dubrovskiy-yevhen-stakelogic/vr-mods-hub",
  "repoStatus": "unconfirmed",
  "assetPattern": "VR-Mods-Hub-*.apk",
  "updatePolicy": "apk",
  "channel": "stable",
  "signerSha256": "117bfbe93153f9ac5504534764dee440a3080b5930bc80f02ad9f6e44928f802"
}
```

- `repoStatus: "unconfirmed"` marks the placeholder. A 404 from it means "no update" and is not shown as an error.
- The Hub loads the object as a synthetic mod with `self=true`. The UI shows it as a banner, not a card.

The `rdr1` entry changes:
- `updatePolicy` changes from `"source-only"` to `"game-build"`;
- `packageNames` and `repo` stay;
- add:

```json
"gameBuild": {
  "targets": [{"packageName": "com.rockstargames.rdr", "engineVariant": "variant-1", "baseVersionCode": 63226194,
               "enginePath": "lib/arm64-v8a/librdr.so", "engineSize": 1323108640, "engineCrc32": "806ae375",
               "engineSha256": "3f80845edec32a663c42a8570e3131446813e695076c4bc96e2142c190bc22f3",
               "stockSignerSha256": ["a54b28d5675941c1d39d6937b4f8e4c69966dede417aca2785bd8dc840c8d1d8"],
               "splits": ["data0","data1","game0","game1","game2","game3"]}],
  "refused": [{"packageName": "com.netflix.NGP.Kamo", "reason": "netflix"}]
}
```

- Classification uses the engine CRC and size from the central directory, which is cheap. The full sha is proved during the rebuild.
- Other mods are untouched. Boost, personal packs, official APK updates and background checks keep working.

## 8. Installed classification (`build/InstalledSet`, pure; `game/InstalledProbe` fills its input)

Input: package, versionCode, signer cert sha list, splitNames, base central directory (name, CRC, size), the `assets/rdrvr/build.json` and `assets/vrmods-hub/revision.json` bytes if present, the manifest sha, and vault membership of the signer.

Rules, first match wins:

| Class | Condition |
|---|---|
| `NOT_INSTALLED` | the package is not installed |
| `NETFLIX` | package in `refused`, or engine CRC/size of variant-2 |
| `UNSUPPORTED` | versionCode, engine CRC/size or split set ≠ target |
| `STOCK` | signer ∈ `stockSignerSha256`, and neither build.json nor revision.json is present |
| `HUB_KEY` | the signer is held in the vault (Hub key or imported kit key) |
| `FOREIGN_MOD` | build.json present and the signer is not held |
| `UNSUPPORTED` | anything else |

The manifest sha is checked against the payload later; failure gives `game.unsupportedInstall`.

## 9. GameJob journal (`build/GameJob` + `build/Journal`, pure; `game/GameJobService` runs it)

### 9.1 File layout

`<files>` = `Context.getFilesDir()`, `<ext>` = `Context.getExternalFilesDir(null)`, `<docs>` = shared `Documents/VRModsHub` through MediaStore.

| Path | Content |
|---|---|
| `<files>/rdr-jobs/active` | runId of the one non-terminal job. Written before the job starts and deleted at a terminal state. This file is the cross-worker lock. |
| `<files>/rdr-jobs/<runId>/journal.json` | the journal. Atomic write: `journal.json.tmp` → fsync → rename; the previous version is kept as `journal.json.bak`. |
| `<files>/rdr-jobs/<runId>/payload.vrmod` | the downloaded pack |
| `<files>/rdr-jobs/<runId>/package-op.json` | the result of the last install/uninstall, written by HubEngine (9.4) |
| `<files>/rdr-jobs/<runId>/log.txt` | append-only, no secrets, at most 1 MiB |
| `<ext>/rdr-set/<runId>/base.apk`, `split_<name>.apk` | the output set. `<apk>.sha256` is written only after the APK is verified. Temp files go to `<ext>/rdr-set/<runId>/tmp/`. |
| `<ext>/rdr-saves/<runId>/` | save backup: by shell `rdrvr/save-export/*`, `save-files.txt`, `vr.cfg`, `graphics.cfg`, `profiles/`; by the Hub (folder source) `save-export/*` only; plus `hashes.txt` (`sha256  relpath`) |
| `<ext>/rdr-saves/<runId>/picked/` | folder source: the copy of the chosen Documents set (`save-list.txt` + the listed saves) |
| `Documents/RDR1VR/saves[/set-N]/` | written by the VR mod (game-owned, section 14.1); the Hub reads it only through the folder the player chose (SAF, persisted READ permission) |
| `<files>/rdr-stock/com.rockstargames.rdr-63226194/AndroidManifest.xml` | the stock manifest, saved at flow (a). Never deleted automatically. |
| `<docs>/rdr1-saves/<yyyyMMdd-HHmmss>/` | second save copy (written by shell, or through MediaStore for the folder source). Never deleted automatically. |
| `<docs>/keys/hub-key-<certSha256[0:8]>.p12` | Hub key export: PKCS12, alias `rdrvr`, the kit's public constant password |
| `<files>/self-update/pending.json` | `{"ts": ms, "versionCode": n}`, written by HubEngine before a self-update commit |

runId = `yyyyMMdd-HHmmss-<8 hex>` (UTC, random suffix).

### 9.2 Journal fields

These files are written with `Json.canonical`.

```
formatVersion 1, runId, flow ("first-install" | "key-update" | "migrate"), modId "rdr1", packageName,
state, waiting ("" | "USER_CONFIRM" | "GAME_START_EXPORT" | "GAME_FIRST_START" | "GAME_START_IMPORT" | "SHELL" | "SPACE" | "RETRY" | "SAVES_FOLDER"),
createdAt, updatedAt (epoch ms), attempt (int),
installedClass, installedSignerSha256, keySha256,
payload {assetName, url, size, sha256, version, buildId, sequence, saveImport (bool, build.json feature apk-save-import-1)},
set {apks: [{split, size, sha256}]},
saves {waived (bool), waiverTyped (string), exportAfter (ms), files: [{path, size, sha256}], docsDir,
       source ("shell" | "folder"), packed (sha256 of the packed import.txt, "" when none), folderWritten (unix s), installedAt (ms),
       folderMissing (bool, only after a Continue at GAME_FIRST_START)},
op {kind ("install" | "uninstall"), sessionId, status, ts},
error {code (message key), state} (empty object when none),
history [{state, ts}] (at most 64 items)
```

### 9.3 States

The order is linear per flow. Every step is idempotent and resumable after a crash, a force-stop or a reboot.

| Flow | States |
|---|---|
| first-install (a) | `CREATED → PREFLIGHT_OK → KEY_READY → PAYLOAD_OK → SET_BUILT → UNINSTALLED → INSTALLED → VERIFIED → DONE` |
| key-update (b) | `CREATED → PREFLIGHT_OK → KEY_READY → PAYLOAD_OK → SET_BUILT (base only) → INSTALLED (INHERIT_EXISTING) → VERIFIED → DONE` |
| migrate (c1) | `CREATED → PREFLIGHT_OK → KEY_READY → PAYLOAD_OK → SET_BUILT → SAVES_EXPORTED → SAVES_BACKED_UP → SAVES_PACKED → UNINSTALLED → INSTALLED → VERIFIED → SAVES_RESTORED → DONE` |

Terminal states are `DONE`, `FAILED` and `CANCELLED`. `FAILED` and `CANCELLED` are allowed only before `UNINSTALLED`. After `UNINSTALLED`, an error keeps the state, sets `error`, and shows the "Finish RDR1 setup" card.

The one exception is the typed **"Stop setup, keep files"** (`STOP`, `GameJob.stopKeepFiles`), offered whenever Cancel is not: after `UNINSTALLED`, while an uninstall request is out, or when the journal cannot be read. It sets `FAILED` with `game.stopped`, deletes nothing (set, payload, `<ext>` save backup and Documents copy stay), abandons uncommitted sessions and releases `active`. The card then shows the set path and the `adb install-multiple` fallback. This is the way out of any state that cannot finish.

C0 (import the PC key) is not a job. After the import, the install classifies as `HUB_KEY` and flow (b) runs.

Per-state meaning:
- `PREFLIGHT_OK`:
  - classification is checked;
  - for flows a and c1, the typed confirmation is recorded;
  - space is checked: flows a and c1 need `setBytes + 3 GiB` allocatable (0.1.3; was `2 × setBytes + 3 GiB`: the uninstall frees the installed set before the install, so one set fits); flow b needs `3 × baseBytes + 1 GiB`;
  - for c1 with saves, a saves source exists: the shell (`saves.source = "shell"`, plus the user-0 uid check), or else a chosen saves folder (`"folder"`, no uid check: SAF works per user); otherwise `game.savesSourceMissing` (the UI offers both before the start).
- `KEY_READY`: the job key is resolved. Flow a uses the Hub key, generated if missing (one per headset). Flow b uses the held signer. Flow c1 uses the Hub key. `keySha256` is recorded.
- `PAYLOAD_OK`: the pack is downloaded, then the digest, size, signature and identity are checked (sections 1-2).
- `SET_BUILT`: every output APK is verified (`ApkVerifier`, signer == `keySha256`, final entry hashes) and its `.sha256` file is written. Resume rebuilds only APKs without a valid `.sha256`.
- `SAVES_EXPORTED`: the user started and quit the game after `exportAfter` (the UI asks not to load a save, because the kit exports only at start). `save-files.txt` (read with `cat`) is newer than `exportAfter`, and every save it lists has a `save-export` copy with the listed size and an mtime > `exportAfter`. Export files the list does not name are stale (a deleted slot; older kits never remove them) and are left out of the backup.
- `SAVES_EXPORTED` (folder source, section 14): the source is decided again at every run of this step: the shell when it is available now, otherwise the chosen folder. Folder: `payload.saveImport` is required (else `game.savesNeedShell`, waiting `SHELL`); no readable folder → waiting `SAVES_FOLDER`; a list not newer than `exportAfter` → waiting `GAME_START_EXPORT`; the newest valid set is copied into `picked/`, checked against its list (`game.savesFolderInvalid`, Retry) and recorded with `saves.folderWritten`.
- `SAVES_BACKED_UP`: both copies are written and match the source hashes, or a typed waiver is recorded. Folder source: the Hub copies `picked/` into `<ext>/rdr-saves/<runId>/save-export/` and writes the Documents copy through MediaStore, then reads both back.
- `SAVES_PACKED` (section 14): when `payload.saveImport` and saves are not waived, the backed-up saves are hashed again, the base is rebuilt with `assets/rdrvr/save-import/import.txt` and the saves (output base item 3b), the set entry of the base is replaced and `saves.packed` records the sha256 of `import.txt`. A base built with other (or no) saves is never reused. Otherwise (waived, or an older payload) the step only advances. A backed-up save with another hash goes back to `SAVES_EXPORTED` (`game.savesChanged`, Retry).
- `UNINSTALLED`, `INSTALLED`: confirmed through `package-op.json`. For c1 the install result's time is recorded as `saves.installedAt`.
- `VERIFIED`:
  - `getPackageInfo` shows the split set, versionCode, signer == `keySha256` and installer == `org.vrmods.hub`;
  - build.json `modVersion` == payload version.
- `VERIFIED` → `SAVES_RESTORED` (c1, folder source): no restore; the base carries the saves and the mod imports them at its first start. Waiting `GAME_START_IMPORT`.
- `VERIFIED` → `SAVES_RESTORED` (c1, shell source, saves not waived): first the read-only owner check (section 10, folder ownership rule) of the game's `files/` and `files/rdrvr/` against the game's app uid (PackageManager, read again at every check):
  - one of them missing, after Continue or Retry pressed in this state: the Hub first starts the game's process without its window (section 10, at most 60 s; the mod's loader creates `rdrvr` after hashing the engine), stops it and checks again. A running game is left alone. Still missing: `saves.folderMissing` is set and the card and the notification show `rdr.wait.GAME_FIRST_START_AGAIN` (the folder is not found, the saves are safe, where the copy is). Not yet checked on a device: that the window-less start of a fresh install creates `rdrvr` within the limit;
  - one of them missing: waiting `GAME_FIRST_START`, no error. The UI asks the player to start Red Dead Redemption once until its main menu (the first start shows the Rockstar screens), quit without starting a new game or loading a save (the kit imports into an empty data folder) and select Continue; Continue and every resume nudge (service restart, package-op receiver) run the check again. A nudge that finds no shell keeps this wait (no error); only Continue shows `game.shellUnavailable`;
  - one of them owned by another uid (e.g. 2000, left by Hub 0.3.0 or adb): `game.dataFolderNotGame`, waiting `RETRY`. Nothing is deleted and both save copies stay; the message tells the player to remove `/sdcard/Android/data/com.rockstargames.rdr/files` (file manager or adb), start the game once, then Retry. Not yet checked: whether clearing the game's storage in Quest Settings also removes that folder (a fix without a PC) is not checked on a device;
  - both owned by the game: the restore runs.
- `SAVES_RESTORED`: shell copied the saves into `…/rdrvr/save-import/` and the configs into `…/rdrvr/`; waiting `GAME_START_IMPORT`. A save whose `save-export` copy already equals the backup (imported from the base at the first start) is not staged, and the configs are still restored; with packed saves the import check runs at once, so one game start after the reinstall finishes the shell flow. The restore creates folders only directly in the game-owned `rdrvr` (`save-import`, `profiles`) with `mkdir` WITHOUT `-p`, never `files/` or `rdrvr/`: if they vanish between the owner check and the mkdir ("No such file"), nothing is created and the job waits `GAME_FIRST_START` again.
- Flow (c1) with saves needs the Hub in Android user 0 (the shell's `/sdcard` is user 0's storage): a game app uid ≥ 100000 is refused in `CREATED` with `game.unsupportedInstall`, before anything changes. Known limit: the restore does not check whether the game process still runs (that needs e.g. `pidof` in the allowlist); the wait texts ask the player to quit the game.
- `DONE`:
  - for c1, folder source: the newest Documents list is newer than `installedAt` and reports `apkImport <runId> imported`, or lists every backed-up save with its hash (`PickedSaves.confirm`). `skipped`/`failed` for this run, or another hash, is `game.importNotConfirmed`; a lost folder permission waits `SAVES_FOLDER`. The folder permission is released at DONE;
  - for c1, shell source: every staged import was renamed to `.done` (or its `save-export` copy equals the backup) and the `.done` bytes equal the backup (the kit renames only after the save is written and its folder synced). A differing later `save-export` is only logged: on the first start of a fresh install the export runs before the import, and the player may have played and saved before the Hub looked. A `.done` with other bytes is `game.importNotConfirmed` (Retry or Stop);
  - the set dir and `<ext>/rdr-saves/<runId>` are deleted, the latter through shell if shell wrote it;
  - `active` is removed.

Guards (each has a unit test with a fake PackagePort and ShellBackend):
1. `uninstall` is called only in `SET_BUILT` (flow a) or `SAVES_PACKED` (flow c1), only when every set APK re-verifies against its `.sha256`, and only when allocatable + the installed game's APK bytes (freed by the uninstall) ≥ `setBytes + 1.5 GiB` (0.1.3). A `game.storage` check records the bytes it asked for as journal `storageNeed`; the card shows it with the free space. Flow c1 with saves: both save copies are proved by hash (shell: `verifyBackup`; folder: the Hub backup file by file and the MediaStore copy), and when `payload.saveImport` the set base must carry `import.txt` with sha256 == `saves.packed` (else `game.contentMismatch`, before anything changed).
2. Flow c1, folder source: right before the uninstall the newest Documents list is read again; a list with another `written` is copied, checked and recorded, and the job backs up and packs again (`SAVES_EXPORTED`, `saves.packed` cleared); no readable folder waits `SAVES_FOLDER` (fail closed); a changed Hub copy backs up again. Shell source: right before the uninstall, the hashes of `save-files.txt` and of the backed-up saves are re-read through shell. If they differ (the game was started again), the job reads the export again and backs up again (`SAVES_EXPORTED`), or waits for a consistent start (`SET_BUILT`, `GAME_START_EXPORT`). Both save copies are proved again by hash (also inside guard 1); a missing or changed copy means a new backup.
3. The set and the `<ext>` backups are deleted only at `DONE`. The `<docs>` copies are never deleted. Stop keeps everything.
4. No job starts or steps while `self-update/pending.json` is younger than 1 h or the self-update install session still exists. A self-update commit (and the confirmation of a pending Hub dialog) is refused while a job runs, has a package op out or a pending system dialog, or has an unreadable journal (`GameJobs.blocksSelfUpdate`); a job idling in `GAME_START_*`, `GAME_FIRST_START`, `RETRY`, `SPACE`, `SHELL` or `SAVES_FOLDER` does not block it, because it resumes from the journal.
5. Cancel is possible only before `UNINSTALLED` and while no uninstall request is out; once a set exists (flows a and c1), also only while the probed game is installed with the signer and versionCode preflight recorded. Cancel and the job thread share one run slot per runId (`GameJob.RUNNING`), so a cancel never deletes the set under a running step.
6. A package op whose result is `-1` (PENDING_USER_ACTION) while HubEngine no longer holds the dialog intent (the Hub process was restarted) waits for Retry instead of 20 minutes; Retry abandons the run's sessions (also the committed one) and requests the install again, or passes guard 1 again and requests the uninstall again. An uninstall result that reports a failure while the package is gone counts as removed.

### 9.4 PackagePort (implemented by HubEngine)

```java
package org.vrmods.hub.build;
public interface PackagePort {
    final class Apk { public final String split; public final java.io.File file;   // split "base" or "data0"…
        public Apk(String split, java.io.File file) { this.split = split; this.file = file; } }
    /** One session: MODE_FULL_INSTALL, or MODE_INHERIT_EXISTING when inherit; setSize(sum); writes "base.apk" / "split_<name>.apk"; commits. Returns the session id. */
    int install(String runId, String packageName, java.util.List<Apk> apks, boolean inherit) throws Exception;
    /** PackageInstaller.uninstall with an IntentSender (REQUEST_DELETE_PACKAGES). */
    void uninstall(String runId, String packageName) throws Exception;
    /** Abandons this run's uncommitted Hub sessions. */
    void abandon(String runId);
    /** Resumable download through HubEngine.transport; verifies size and sha256. */
    java.io.File download(String url, long size, String sha256, java.io.File dest, java.util.function.LongConsumer progress) throws Exception;
    /** Raw JSON text of GET /repos/{repo}/releases/latest through HubEngine.transport (read-only). */
    String latestReleaseJson(String repo) throws Exception;
}
```

Result delivery:
- `InstallResultReceiver`, with extra `runId`, writes `<files>/rdr-jobs/<runId>/package-op.json` atomically: `{"kind","message","sessionId","status","ts"}`. `status` is the PackageInstaller status; `-1` = PENDING_USER_ACTION, which uses the existing confirm path.
- It then tries `startForegroundService(Intent(action "org.vrmods.hub.action.GAME_JOB_RESUME", component ".game.GameJobService", extra runId))` inside try/catch.
- GameJob also polls `package-op.json` every 1 s while it waits, and on resume. `op.sessionId` binds a result to its request.

Test seams in HubEngine (package-private static fields, set by the device tests through reflection):
- `static volatile Transport transport`, with `interface Transport { java.net.HttpURLConnection open(java.net.URL url) throws java.io.IOException; }`. The default is the current connect behaviour. All GitHub API, asset and pack traffic goes through it.
- `static volatile int userActionRequirement = 1` (`USER_ACTION_REQUIRED`). It is applied to every non-self session on API 31+. Self-update always uses `USER_ACTION_NOT_REQUIRED`.

## 10. ShellBackend (`build/ShellBackend.java`; the device tests have their own implementation)

```java
package org.vrmods.hub.build;
public interface ShellBackend extends java.io.Closeable {
    final class Result { public final int exitCode; public final String output;
        public Result(int exitCode, String output) { this.exitCode = exitCode; this.output = output; } }
    String name();                 // "local-adb" | "instrumentation"
    boolean available();           // a cheap probe; never shows a prompt
    /** Runs one command as uid 2000 (shell). The command must take ≤ 10 s and produce ≤ 64 KiB of output; otherwise IOException. */
    Result run(String command) throws java.io.IOException;
}
```

- Both implementations send `(<command>) 2>&1; echo __VRMODS_RC=$?` and parse the last line into `exitCode`. LocalAdbClient `shell:` has no exit status.
- Production: `game/LocalAdbShell` uses `LocalAdbClient`.
- Tests: `tests/device/.../InstrumentationShell` uses `UiAutomation.executeShellCommand`.
- The shell is used only when `saves.source = "shell"` (section 14); the folder source runs no command at all.
- Only `build/SaveBridge` builds commands, from constants plus paths quoted by `build/ShellQuote`. Allowed path roots:
  - `/sdcard/Android/data/com.rockstargames.rdr/files/rdrvr/`
  - `/sdcard/Android/data/org.vrmods.hub/files/rdr-saves/`
  - `/sdcard/Documents/VRModsHub/rdr1-saves/`
- Allowed commands: `ls -la`, `stat -c '%n|%s|%Y'`, `stat -c '%n|%u'` (read-only owner check, only on exactly `'/sdcard/Android/data/com.rockstargames.rdr/files'` and `'…/files/rdrvr'`, `ShellQuote.quoteOwnerCheck`; `files/` is not a root for any other command), `sha256sum`, `cat` (only the game's `rdrvr/save-files.txt`), `mkdir -p` (only the Hub's backup folders, never in the game folder), `mkdir` without `-p` (only `rdrvr/save-import` and `rdrvr/profiles`, after the owner check; "File exists" is fine, "No such file" means the folder vanished), `cp -p` (one file per command), and `rm -rf` only under the Hub's own `rdr-saves/<runId>`. `GameJob.wakeGame` (the window-less start for the export, the first start and the import) adds three fixed commands with the checked package name: `pidof <package>`, `am broadcast -n <package>/androidx.profileinstaller.ProfileInstallReceiver -a androidx.profileinstaller.action.BENCHMARK_OPERATION --include-stopped-packages` (a new or force-stopped install is "stopped") and `am force-stop <package>`. No user text ever reaches a command.
- Folder ownership rule: the uninstall in flow c1 removes `/sdcard/Android/data/com.rockstargames.rdr`. Hub 0.3.0's restore then made `files/` and `files/rdrvr/` through the shell (uid 2000, gid 1078 `ext_data_rw`, mode 2770); the FUSE layer fixed only the package folder (game uid), so the game got EACCES creating `rdrvr/vulkan-trace.tmp`, its preflight failed and it could never import. Once the game has created `files/rdrvr` itself (one start), shell-made subfolders and files inside it work: a shell-made `save-import` (owner 2000) with shell-copied `.SAV` files was imported and renamed to `.done`, and shell-copied `vr.cfg`, `graphics.cfg` and profiles are fine because the game rewrites configs with `.tmp` + rename inside `rdrvr`. Hence the Hub never creates `files/` or `files/rdrvr/` (section 9.3, `GAME_FIRST_START`).
- Device test seams (opt-in, `tests/run-device-smoke.ps1`; both need `-ConfirmRealGame`, also checked inside the instrumentation for every mode): `-HostUninstall` runs `pm uninstall --user <the Hub's user> com.rockstargames.rdr` once when the job waits `USER_CONFIRM` for an uninstall with prompts off (on Quest the adopted `DELETE_PACKAGES` identity still gets PENDING_USER_ACTION; real users always confirm the uninstall), never for installs; `-HostGameStart` starts the game's launcher activity (`cmd package resolve-activity --brief`, `am start`; works while the headset sleeps) when the job waits `GAME_FIRST_START` or `GAME_START_IMPORT`, waits up to 90 s for `rdrvr` owned by the game uid or every staged import renamed to `.done`, lets the kit settle (at least 10 s after the import / 5 s after the folders, then until `save-transfer.log`, `save-files.txt`, the configs and `save-export` are unchanged for 6 s, at most 45 s), then `am force-stop --user` and a job nudge. Another start for the same wait only after the job re-checked (journal `updatedAt` moved), the wait stayed 10 s and 60 s passed since the last start (never during the restore); at most 3 per wait. `rdr-migrate -HostUninstall -HostGameStart` runs to `DONE`. Without `-HostGameStart`, `rdr-migrate-finish` resumed from `GAME_FIRST_START` stops at `SAVES_RESTORED`/`GAME_START_IMPORT` and prints the next step (a second start and a second finish run).
- Restore skips a save whose `save-import/<name>.done` already holds the backed-up bytes (the game imported it after an earlier restore whose state was never recorded), and then leaves the configs alone, so newer progress is not overwritten.

## 11. Kit SaveTransfer change (`native/src/diagnostics/SaveTransfer.h`)

- Today, when `found.empty()`, every import is `SKIPPED (no save dir known)`.
- New behaviour: accept a name `<dir>__<file>` where:
  - `<dir>` and `<file>` match `[A-Za-z0-9._-]+`, contain no `__`, and are not `.` or `..`;
  - the name ends in `.SAV` (any case);
  - exactly one `__` is present.
- The target is `root/<dir>/<file>`: `mkdir(root/<dir>, 0770)`, then the existing tmp + rename copy, then the rename to `.done`. Any other name stays SKIPPED.
- `root` is still the first existing data dir.
- Add a host test `tools/test-save-transfer.cpp`.
- Section 14 (kit 0.3.1): (A) at the start that writes `save-export`, the same saves plus `save-list.txt` also go to `Documents/RDR1VR/saves` (falling back to `set-2` … `set-9`), only when the game has saves; (B) the Java loader stages `assets/rdrvr/save-import/*` of its own base into `rdrvr/apk-import/` before `System.loadLibrary`, and the native SaveTransfer imports them into an empty data folder (once, `applied` marker) before the export, so the same start exports and lists them. `build.json` carries `"features": ["apk-save-import-1", "documents-saves-1"]`. An import whose bytes equal the existing target is renamed to `.done` without a backup.

## 12. Message keys (thrown by `org.vrmods.hub.build` / `game`; localized, EN + RU at least, and `merge-locales.mjs` must pass)

`game.invalidPack`, `game.untrustedPack`, `game.hubTooOld`, `game.rollback`, `game.alreadyInstalled`, `game.unsupportedInstall`, `game.contentMismatch`, `game.engineMismatch`, `game.fillMismatch`, `game.deltaMismatch`, `game.signingFailed`, `game.storage`, `game.netflix`, `game.shellUnavailable`, `game.savesChanged`, `game.savesNotExported`, `game.importNotConfirmed`, `game.installFailed`, `game.uninstallFailed`, `game.cancelled`, `game.busySelfUpdate`, `game.busyJob`, `game.stopped`, `game.dataFolderNotGame` (retryable), `game.savesSourceMissing`, `game.savesNeedShell` (both wait `SHELL`), `game.savesFolderInvalid` (all retryable). UI wait texts: `rdr.wait.GAME_FIRST_START`, `rdr.wait.SAVES_FOLDER`, `rdr.wait.GAME_START_IMPORT_FOLDER`.

## 13. Package rules

- `org.vrmods.hub.build` is pure Java 17 + apksig: no `android.*`, no `org.json`. It is compiled and tested on the PC by `tests/run-build-tests.ps1`.
- Android glue goes in `org.vrmods.hub.game`.

## 14. Saves without ADB

Players without a local ADB connection can still move their saves in flow c1: the VR mod writes them to a shared folder, the player chooses that folder in the system picker, and the Hub packs the saves into the base it builds. The mod imports them at its first start, so no shell is needed after the reinstall.

### 14.1 Documents folder (written by the mod, kit feature `documents-saves-1`)

- Root `/sdcard/Documents/RDR1VR/saves/`. Set folders, tried in order: `saves/`, `saves/set-2/` … `saves/set-9/`. Android orphans shared files when the app that made them is uninstalled; a reinstalled game cannot replace them and moves on to the next set folder.
- Inside a set folder: the saves under their `save-export` names (`files__RDR2SAVE0.SAV`) and `save-list.txt`, written last (tmp, rename). ASCII, LF, tab-separated:
  ```
  # rdrvr documents save list v1
  written	<unix seconds>
  build	<RDRVR_BUILD_ID or "host">
  apkImport	<runId or ->	<none|imported|skipped|failed>
  save	<private rel path, e.g. files/RDR2SAVE0.SAV>	<size>	<mtime>	<sha256 lowercase>
  ...
  end	<number of save lines>
  ```
- The Hub (`build/PickedSaves.parse`) refuses a list without the header or `end`, with a wrong count, a bad sha, a rel that does not flatten (`/` → `__`) to a valid 14.2 name, duplicates, no saves, more than 32 saves, a save outside 1 B..64 MiB, or more than 256 MiB in total. Unknown lower-case keys are ignored. The newest `written` whose listed files are all present with the listed sizes is used (`PickedSaves.choose`).
- The mod never deletes the player's files there; the list alone defines the current set.

### 14.2 Saves inside `base.apk` (added by the Hub)

- `assets/rdrvr/save-import/import.txt`:
  ```
  # rdrvr apk save import v1
  id	<Hub runId>
  save	<name>	<size>	<sha256>
  ```
  saves sorted by name (`PickedSaves.importTxt`, canonical bytes).
- `assets/rdrvr/save-import/<name>` for each listed save: `SaveBridge.importable(name)` and `(?i)[A-Za-z0-9._-]+__(RDR2SAVE[0-9]{1,2}|RDR2EXTRAS)\.SAV`; at most 32 files, each 1 B..64 MiB, 256 MiB in total; deflated (output base item 3b).
- The ownership profile still contains the prefix (an input base's packed saves are skipped as class 4 and never carried into the next build); a payload entry may never use it (2.2).

### 14.3 APK import staging (mod, kit feature `apk-save-import-1`)

`/sdcard/Android/data/com.rockstargames.rdr/files/rdrvr/apk-import/`: `import.txt` (byte copy), the staged saves, `pending` (`<runId>\t<sha256(import.txt)>`, written last by the Java loader) and `applied` (`<runId>\t<sha>\t<imported|skipped|failed>\t<unix s>`, written by native). The import runs once, only into a game without saves; "clear storage" removes both folders, so the saves still in the APK are imported again into the empty game.

### 14.4 Hub flow

- Sources: the shell when it is available (unchanged), else the chosen folder (`game/SavesFolder`: `ACTION_OPEN_DOCUMENT_TREE`, `EXTRA_INITIAL_URI` = `primary:Documents/RDR1VR/saves` or `primary:Documents`, persisted READ permission, request code 73; a pick of `Documents/RDR1VR` or `Documents` descends into `saves`). The Hub never asks for a storage permission.
- The folder source needs a payload with `apk-save-import-1` (`payload.saveImport`); an older payload without a shell is `game.savesNeedShell`.
- With `payload.saveImport` the shell source packs the saves too, and keeps its own restore for the configs.
- UI: the update dialog shows "Local ADB is connected" when the shell is up; otherwise the pairing controls of the Performance page (pairing code + port) and "Choose saves folder" with the folder status. Start needs the typed phrase and a source. A running job shows "Choose saves folder" while it waits for the folder or a game start (folder source), and the pairing controls while it waits for the shell or the folder.
- Not yet checked on a device: EACCES on replacing an earlier install's Documents files (set-N fallback); an `ACTION_OPEN_DOCUMENT_TREE` handler on Quest and `EXTRA_INITIAL_URI`; the Hub reading shell-copied files in shell-made folders of its own `rdr-saves/<runId>/` (shell source pack); the persisted tree permission still reading the folder after the reinstall writes `set-N`.
