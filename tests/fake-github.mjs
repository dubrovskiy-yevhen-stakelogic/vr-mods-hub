#!/usr/bin/env node
// Local, read-only stand-in for the GitHub releases API used by Hub device tests (docs/GAME-BUILD-PACK.md).
// It never contacts GitHub. The headset reaches it through `adb reverse tcp:<port> tcp:<port>` and the
// instrumentation-only HubEngine.transport seam, which rewrites api.github.com / github.com / asset hosts to
// https://127.0.0.1:<port> and pins the generated test certificate (tests/build-install-fixtures.ps1 -GameFixtures).
//
//   node tests/fake-github.mjs --port 18443 --pfx work/fake-github/tls.p12 --pfx-pass-file work/fake-github/tls.password \
//        --repo dubrovskiy-yevhen-stakelogic/rdr1-quest=<payload dir> [--repo o/r=<dir>[@tag]] \
//        [--redirect-assets] [--drop-once-after <bytes>] [--log <file.jsonl>]
//   node tests/fake-github.mjs --self-test
//
// Served routes (GET and HEAD):
//   /repos/<o>/<r>/releases/latest        release JSON (404 for unknown repos: "no release")
//   /repos/<o>/<r>/releases               [release JSON]
//   /repos/<o>/<r>/releases/tags/<tag>    release JSON
//   /<o>/<r>/releases/download/<tag>/<n>  asset bytes, or 302 to release-assets.githubusercontent.com with --redirect-assets
//   /fake-assets/<o>/<r>/<tag>/<n>        asset bytes (redirect target)
// Asset bytes support single `Range: bytes=a-` / `bytes=a-b` requests (206 + Content-Range), like GitHub's CDN.
import {createServer as createHttpsServer} from 'node:https';
import {createServer as createHttpServer, request as httpRequest} from 'node:http';
import {createHash} from 'node:crypto';
import {createReadStream, readFileSync, readdirSync, statSync, appendFileSync} from 'node:fs';
import {join, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {mkdtempSync, writeFileSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';

const REPO = /^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/;
const ASSET = /^[A-Za-z0-9._+-]{1,200}$/;
const RDR_ASSET = /^VRMods-[a-z0-9_-]+?-([0-9][A-Za-z0-9._-]{0,63})-[a-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+-variant-[0-9]{1,3}\.vrmod$/;
const HUB_ASSET = /^VR-Mods-Hub-((?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]?)\.(?:0|[1-9][0-9]?))\.apk$/;

export function parseArgs(argv) {
  const options = {port: 18443, host: '127.0.0.1', repos: [], redirectAssets: false, dropOnceAfter: -1, log: '', pfx: '', pfxPassFile: '', http: false, selfTest: false};
  for (let i = 0; i < argv.length; i++) {
    const name = argv[i], value = () => { if (i + 1 >= argv.length) throw new Error(`${name} needs a value`); return argv[++i]; };
    if (name === '--port') options.port = Number.parseInt(value(), 10);
    else if (name === '--host') options.host = value();
    else if (name === '--pfx' || name === '--cert') options.pfx = value();
    else if (name === '--pfx-pass-file') options.pfxPassFile = value();
    else if (name === '--repo') options.repos.push(parseRepo(value()));
    else if (name === '--redirect-assets') options.redirectAssets = true;
    else if (name === '--drop-once-after') options.dropOnceAfter = Number.parseInt(value(), 10);
    else if (name === '--log') options.log = value();
    else if (name === '--http') options.http = true;
    else if (name === '--self-test') options.selfTest = true;
    else throw new Error(`Unknown option ${name}`);
  }
  if (!Number.isInteger(options.port) || options.port < 0 || options.port > 65535) throw new Error('Invalid --port');
  if (options.host !== '127.0.0.1' && options.host !== '::1' && options.host !== 'localhost') throw new Error('The fake server binds to loopback only');
  return options;
}

function parseRepo(text) {
  const at = text.indexOf('=');
  if (at <= 0) throw new Error('--repo expects <owner>/<repo>=<dir>[@tag]');
  const name = text.slice(0, at);
  let dir = text.slice(at + 1), tag = '';
  const tagAt = dir.lastIndexOf('@');
  if (tagAt > 0 && !dir.slice(tagAt + 1).includes('/') && !dir.slice(tagAt + 1).includes('\\')) { tag = dir.slice(tagAt + 1); dir = dir.slice(0, tagAt); }
  if (!REPO.test(name) || name.includes('..')) throw new Error(`Invalid repo name ${name}`);
  return {name, dir: resolve(dir), tag};
}

/** Version for the release tag, read from the asset names when no @tag was given. */
export function inferTag(names) {
  const versions = new Set();
  for (const name of names) {
    const rdr = RDR_ASSET.exec(name), hub = HUB_ASSET.exec(name);
    if (rdr) versions.add(rdr[1]); else if (hub) versions.add(hub[1]);
  }
  if (versions.size !== 1) throw new Error(`Cannot infer one release version from ${JSON.stringify(names)}; pass --repo o/r=<dir>@<tag>`);
  return 'v' + [...versions][0];
}

function sha256File(path) {
  const hash = createHash('sha256');
  const fd = readFileSync(path); // Fixture and payload assets are at most 256 MiB (PersonalFeed MAX_PACK_BYTES).
  hash.update(fd);
  return hash.digest('hex');
}

/** Scans each repo directory once at start. Changing files later needs a restart (digests are cached). */
export function loadReleases(repos) {
  const releases = new Map();
  let id = 1000;
  for (const repo of repos) {
    // Only release assets: signed packs and Hub APKs. Recipes, reports and notes in the same directory are not served.
    const files = readdirSync(repo.dir, {withFileTypes: true}).filter(entry => entry.isFile() && !entry.name.startsWith('.') && ASSET.test(entry.name)
      && (entry.name.endsWith('.vrmod') || entry.name.endsWith('.apk'))).map(entry => entry.name).sort();
    if (files.length === 0) throw new Error(`No assets in ${repo.dir}`);
    const tag = repo.tag || inferTag(files);
    if (!/^[A-Za-z0-9._-]{1,80}$/.test(tag)) throw new Error(`Invalid tag ${tag}`);
    let notes = 'Local test release served by tests/fake-github.mjs. Not published.';
    try { notes = readFileSync(join(repo.dir, 'release-notes.txt'), 'utf8').slice(0, 12000); } catch { /* optional */ }
    const assets = files.map(name => {
      const path = join(repo.dir, name), stat = statSync(path);
      return {id: ++id, name, path, size: stat.size, digest: 'sha256:' + sha256File(path), mtime: stat.mtime};
    });
    const published = new Date(Math.max(...assets.map(asset => asset.mtime.getTime()))).toISOString().replace(/\.\d{3}Z$/, 'Z');
    releases.set(repo.name, {repo: repo.name, tag, notes, published, id: ++id, assets});
  }
  return releases;
}

function releaseJson(release) {
  return {
    url: `https://api.github.com/repos/${release.repo}/releases/${release.id}`,
    html_url: `https://github.com/${release.repo}/releases/tag/${release.tag}`,
    id: release.id, tag_name: release.tag, name: release.tag, body: release.notes,
    draft: false, prerelease: false, created_at: release.published, published_at: release.published,
    assets: release.assets.map(asset => ({
      url: `https://api.github.com/repos/${release.repo}/releases/assets/${asset.id}`,
      id: asset.id, name: asset.name, label: '', state: 'uploaded', size: asset.size, digest: asset.digest,
      content_type: asset.name.endsWith('.apk') ? 'application/vnd.android.package-archive' : 'application/octet-stream',
      created_at: release.published, updated_at: release.published, download_count: 0,
      browser_download_url: `https://github.com/${release.repo}/releases/download/${release.tag}/${asset.name}`,
    })),
  };
}

export function parseRange(header, size) {
  if (header === undefined) return null;
  const match = /^bytes=(\d+)-(\d*)$/.exec(String(header).trim());
  if (!match) return {invalid: true};
  const start = Number(match[1]), end = match[2] === '' ? size - 1 : Math.min(Number(match[2]), size - 1);
  if (!Number.isSafeInteger(start) || start >= size || end < start) return {invalid: true};
  return {start, end};
}

export function createHandler(releases, options, log) {
  let dropped = false;
  const json = (res, status, body, head) => {
    const bytes = Buffer.from(JSON.stringify(body));
    res.writeHead(status, {'Content-Type': 'application/json; charset=utf-8', 'Content-Length': bytes.length, 'Cache-Control': 'no-store'});
    res.end(head ? undefined : bytes);
  };
  const sendAsset = (req, res, release, asset) => {
    const range = parseRange(req.headers.range, asset.size);
    if (range && range.invalid) { res.writeHead(416, {'Content-Range': `bytes */${asset.size}`}); res.end(); return 416; }
    const start = range ? range.start : 0, end = range ? range.end : asset.size - 1, length = end - start + 1;
    const headers = {'Content-Type': 'application/octet-stream', 'Content-Length': length, 'Accept-Ranges': 'bytes', 'ETag': `"${asset.digest.slice(7, 39)}"`};
    if (range) headers['Content-Range'] = `bytes ${start}-${end}/${asset.size}`;
    res.writeHead(range ? 206 : 200, headers);
    if (req.method === 'HEAD') { res.end(); return range ? 206 : 200; }
    const stream = createReadStream(asset.path, {start, end});
    if (options.dropOnceAfter >= 0 && !dropped && length > options.dropOnceAfter) {
      // Resume test: cut the first full-size transfer after N bytes, once.
      dropped = true;
      let sent = 0;
      stream.on('data', chunk => {
        const room = options.dropOnceAfter - sent;
        if (room <= 0) return;
        const part = chunk.length > room ? chunk.subarray(0, room) : chunk;
        sent += part.length;
        res.write(part);
        if (sent >= options.dropOnceAfter) { stream.destroy(); res.destroy(); }
      });
      stream.on('error', () => res.destroy());
      return 'dropped';
    }
    stream.on('error', () => res.destroy());
    stream.pipe(res);
    return range ? 206 : 200;
  };
  return (req, res) => {
    const started = Date.now();
    let status = 0;
    try {
      const url = new URL(req.url, 'https://fake.invalid');
      const parts = url.pathname.split('/').filter(Boolean).map(part => decodeURIComponent(part));
      if (req.method !== 'GET' && req.method !== 'HEAD') { status = 405; res.writeHead(405, {Allow: 'GET, HEAD'}); res.end(); return; }
      const head = req.method === 'HEAD';
      if (parts[0] === 'repos' && parts.length >= 4 && parts[3] === 'releases') {
        const release = releases.get(`${parts[1]}/${parts[2]}`);
        if (!release) { status = 404; json(res, 404, {message: 'Not Found', documentation_url: 'https://docs.github.com/rest'}, head); return; }
        if (parts.length === 5 && parts[4] === 'latest') { status = 200; json(res, 200, releaseJson(release), head); return; }
        if (parts.length === 4) { status = 200; json(res, 200, [releaseJson(release)], head); return; }
        if (parts.length === 6 && parts[4] === 'tags' && parts[5] === release.tag) { status = 200; json(res, 200, releaseJson(release), head); return; }
        status = 404; json(res, 404, {message: 'Not Found'}, head); return;
      }
      let release = null, assetName = '';
      if (parts.length === 6 && parts[2] === 'releases' && parts[3] === 'download') {
        release = releases.get(`${parts[0]}/${parts[1]}`);
        if (release && parts[4] !== release.tag) release = null;
        assetName = parts[5];
        if (release && options.redirectAssets) {
          const asset = release.assets.find(item => item.name === assetName);
          if (asset) {
            status = 302;
            res.writeHead(302, {Location: `https://release-assets.githubusercontent.com/fake-assets/${release.repo}/${release.tag}/${encodeURIComponent(asset.name)}`, 'Content-Length': 0});
            res.end(); return;
          }
        }
      } else if (parts.length === 5 && parts[0] === 'fake-assets') { // /fake-assets/<o>/<r>/<tag>/<name>
        release = releases.get(`${parts[1]}/${parts[2]}`);
        if (release && parts[3] !== release.tag) release = null;
        assetName = parts[4];
      }
      const asset = release && release.assets.find(item => item.name === assetName);
      if (!asset) { status = 404; res.writeHead(404, {'Content-Type': 'text/plain'}); res.end(head ? undefined : 'Not Found'); return; }
      status = sendAsset(req, res, release, asset);
    } catch (error) {
      status = 500;
      if (!res.headersSent) res.writeHead(500, {'Content-Type': 'text/plain'});
      res.end();
    } finally {
      log({ts: started, method: req.method, path: req.url, range: req.headers.range || '', originalHost: req.headers['x-fake-github-host'] || '', status});
    }
  };
}

export function startServer(options) {
  const releases = loadReleases(options.repos);
  const log = record => {
    const line = JSON.stringify(record);
    if (!options.quiet) console.log(line);
    if (options.log) appendFileSync(options.log, line + '\n');
  };
  const handler = createHandler(releases, options, log);
  let server;
  if (options.http) server = createHttpServer(handler);
  else {
    if (!options.pfx || !options.pfxPassFile) throw new Error('--pfx and --pfx-pass-file are required (generate them with tests/build-install-fixtures.ps1 -GameFixtures)');
    const passphrase = readFileSync(options.pfxPassFile, 'utf8').split(/\r?\n/)[0];
    server = createHttpsServer({pfx: readFileSync(options.pfx), passphrase, minVersion: 'TLSv1.2'}, handler);
  }
  return new Promise((resolvePromise, reject) => {
    server.once('error', reject);
    server.listen(options.port, options.host, () => resolvePromise({server, releases, port: server.address().port}));
  });
}

function fetchLocal(port, path, headers = {}) {
  return new Promise((resolvePromise, reject) => {
    const req = httpRequest({host: '127.0.0.1', port, path, headers}, res => {
      const chunks = [];
      res.on('data', chunk => chunks.push(chunk));
      const done = () => resolvePromise({status: res.statusCode, headers: res.headers, body: Buffer.concat(chunks)});
      res.on('end', done);
      res.on('close', done); // a cut transfer may only close; the caller compares the body length
      res.on('error', reject);
    });
    req.on('error', reject);
    req.end();
  });
}

async function selfTest() {
  const dir = mkdtempSync(join(tmpdir(), 'fake-github-'));
  let server;
  let checks = 0;
  const check = (value, message) => { if (!value) throw new Error('FAIL ' + message); checks++; };
  try {
    const payload = Buffer.alloc(70000);
    for (let i = 0; i < payload.length; i++) payload[i] = (i * 31 + 7) & 255;
    const name = 'VRMods-rdr1-0.3.0-com.rockstargames.rdr-variant-1.vrmod';
    writeFileSync(join(dir, name), payload);
    check(inferTag([name]) === 'v0.3.0', 'RDR asset version inferred');
    check(inferTag(['VR-Mods-Hub-0.3.12.apk']) === 'v0.3.12', 'Hub asset version inferred');
    let threw = false; try { inferTag(['a.vrmod']); } catch { threw = true; } check(threw, 'Unknown asset names need an explicit tag');
    const options = {...parseArgs(['--http', '--port', '0', '--redirect-assets', '--drop-once-after', '1000', '--repo', `o/rdr=${dir}`]), quiet: true};
    const started = await startServer(options);
    server = started.server;
    const port = started.port;
    const latest = await fetchLocal(port, '/repos/o/rdr/releases/latest');
    check(latest.status === 200, 'latest release served');
    const release = JSON.parse(latest.body.toString('utf8'));
    check(release.tag_name === 'v0.3.0' && release.draft === false && release.prerelease === false, 'stable release tag');
    const asset = release.assets[0];
    const digest = createHash('sha256').update(payload).digest('hex');
    check(asset.name === name && asset.size === payload.length && asset.digest === 'sha256:' + digest, 'asset name, size and digest');
    check(asset.browser_download_url === `https://github.com/o/rdr/releases/download/v0.3.0/${name}`, 'official-shaped download URL');
    check((await fetchLocal(port, '/repos/o/missing/releases/latest')).status === 404, 'unknown repo is 404 (unconfirmed hub repo = no update)');
    const redirect = await fetchLocal(port, `/o/rdr/releases/download/v0.3.0/${name}`);
    check(redirect.status === 302 && redirect.headers.location === `https://release-assets.githubusercontent.com/fake-assets/o/rdr/v0.3.0/${name}`, 'asset redirect to CDN host');
    const target = new URL(redirect.headers.location).pathname;
    let dropped = false;
    try { const first = await fetchLocal(port, target); dropped = first.body.length < payload.length; } catch { dropped = true; }
    check(dropped, 'first transfer is cut once (resume test)');
    const resumed = await fetchLocal(port, target, {Range: 'bytes=1000-'});
    check(resumed.status === 206 && resumed.headers['content-range'] === `bytes 1000-${payload.length - 1}/${payload.length}`, 'range resume 206 + Content-Range');
    check(resumed.body.equals(payload.subarray(1000)), 'range bytes exact');
    const full = await fetchLocal(port, target);
    check(full.status === 200 && full.body.equals(payload), 'full transfer after the single drop');
    check((await fetchLocal(port, target, {Range: `bytes=${payload.length}-`})).status === 416, 'unsatisfiable range 416');
    check((await fetchLocal(port, '/fake-assets/o/rdr/v9.9.9/' + name)).status === 404, 'wrong tag 404');
    console.log(`PASS ${checks} fake GitHub server checks`);
  } finally {
    if (server) await new Promise(done => server.close(done));
    rmSync(dir, {recursive: true, force: true});
  }
}

const isMain = process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  try {
    const options = parseArgs(process.argv.slice(2));
    if (options.selfTest) await selfTest();
    else {
      if (options.repos.length === 0) throw new Error('Pass at least one --repo <owner>/<repo>=<dir>[@tag]');
      const {releases, port} = await startServer(options);
      for (const release of releases.values()) {
        console.log(`serving ${release.repo} ${release.tag}: ${release.assets.map(asset => `${asset.name} (${asset.size} bytes, ${asset.digest.slice(0, 19)}...)`).join(', ')}`);
      }
      console.log(`fake GitHub listening on ${options.http ? 'http' : 'https'}://${options.host}:${port} (loopback only; read-only)`);
    }
  } catch (error) {
    console.error(String(error && error.message || error));
    process.exitCode = 1;
  }
}
