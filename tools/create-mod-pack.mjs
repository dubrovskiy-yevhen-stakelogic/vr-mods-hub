import {readFile, readdir} from 'node:fs/promises';
import {createHash, createPrivateKey, createPublicKey, sign, verify} from 'node:crypto';
import {dirname, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {readZip, entryBytes, entryHash, writeZip, apkIdentity, signatureEntry, safePath, canonicalJson, parseCanonicalJson} from './lib/mod-pack-zip.mjs';

const root=resolve(dirname(fileURLToPath(import.meta.url)),'..');
const configurations={
 'vice-city':{packages:['com.miamivr.quest'],marker:'Lcom/miamivr/quest/SaveProvider;',libraries:['libmiamivr.so','libopenxr_loader.so','libc++_shared.so'],asset:/^assets\/miamivr\/[A-Za-z0-9_./-]+$/},
 'san-andreas':{packages:['com.rockstargames.gtasa'],marker:'Lcom/savr/SavrApplication;',libraries:['libsavr.so','libopenxr_loader.so'],engine:'lib/arm64-v8a/libGame.so',engines:['4c6a7445e30b27afdda781302e4db9bac89c28fc1181b68b1eef16f84d6a282e'],asset:/^assets\/savr_defaults\/vr_(driving|appearance|basketball|calib|graphics|holsters|hud|locomotion)\.ini$/},
 'rdr1':{packages:['com.rockstargames.rdr','com.netflix.NGP.Kamo'],marker:'Lorg/rdrvr/bootstrap/RdrVrApplication;',libraries:['librdrvr.so','libVkLayer_RDR2_raw_worker28.so','libopenxr_loader.so'],engine:'lib/arm64-v8a/librdr.so',engines:['3f80845edec32a663c42a8570e3131446813e695076c4bc96e2142c190bc22f3','0f288e2f9255d04277190bb5ffca742ec395d33a47fb305ddb22b9f0e904ef72'],asset:/^assets\/(rdrvr\/build\.json|licenses\/(OpenXR-LICENSE|MiamiVR-Quest-LICENSE|UltimateXR-LICENSE|NVIDIA-FXAA-3\.11)\.txt)$/}
};
const USAGE=['Usage:',
 '  node tools/create-mod-pack.mjs --base BASE.apk --updated UPDATED.apk --mod ID --version VERSION --out UPDATE.vrmod [--key PATH] [--key-id ID] [--trust PATH] [--sequence N] [--build-id SHA256]',
 '  node tools/create-mod-pack.mjs --recipe RECIPE_DIR --out OUTDIR [--key PATH] [--key-id ID] [--trust PATH] [--sequence N]'].join('\n');
export function argsFor(argv){const result={};for(let i=0;i<argv.length;i++){if(argv[i]==='--test-fixture'){result.testFixture=true;continue;}if(!/^--(base|updated|mod|version|build-id|sequence|out|key|key-id|trust|recipe)$/.test(argv[i])||!argv[i+1])throw Error(USAGE);const key=argv[i].slice(2);if(Object.hasOwn(result,key))throw Error(`Duplicate --${key}`);result[key]=argv[++i];}
 if(result.recipe){for(const key of ['base','updated','mod','version','build-id','testFixture'])if(Object.hasOwn(result,key))throw Error(`--${key} is not used with --recipe`);if(!result.out)throw Error('Missing --out');return result;}
 for(const key of ['base','updated','mod','version','out'])if(!result[key])throw Error(`Missing --${key}`);return result;}
const sha=bytes=>createHash('sha256').update(bytes).digest('hex');
async function findLoader(zip,marker){const matches=[];for(const name of zip.entries.keys())if(/^classes(?:[2-9]|[1-9][0-9]+)?\.dex$/.test(name)&&(await entryBytes(zip,name,128*1024*1024)).includes(Buffer.from(marker)))matches.push(name);if(matches.length!==1)throw Error(`Expected exactly one existing mod loader DEX, found ${matches.length}`);return matches[0];}

export async function createPack(args){
 const fixture=args.testFixture&&args.mod==='smoke-fixture';
 const config=fixture?{packages:['org.vrmods.hub.fixture'],libraries:[],asset:/^assets\/rdrvr\/build\.json$/}:configurations[args.mod];if(!config)throw Error('Supported mods: vice-city, san-andreas, rdr1');
 if(!/^[0-9][0-9A-Za-z.+_-]{0,63}$/.test(args.version))throw Error('Invalid mod version');
 const sequence=args.sequence===undefined?Date.now():Number(args.sequence);if(!Number.isSafeInteger(sequence)||sequence<1)throw Error('Sequence must be a positive safe integer');
 const [base,updated]=await Promise.all([readZip(resolve(args.base)),readZip(resolve(args.updated))]);
 const [baseIdentity,newIdentity]=await Promise.all([entryBytes(base,'AndroidManifest.xml',4*1024*1024).then(apkIdentity),entryBytes(updated,'AndroidManifest.xml',4*1024*1024).then(apkIdentity)]);
 if(!config.packages.includes(baseIdentity.packageName)||newIdentity.packageName!==baseIdentity.packageName||newIdentity.versionCode!==baseIdentity.versionCode)throw Error('Package/base version mismatch; this pack format preserves the installed retail versionCode');
 const [loader,newLoader]=config.marker?await Promise.all([findLoader(base,config.marker),findLoader(updated,config.marker)]):[null,null];if(loader!==newLoader)throw Error('Loader DEX changed its filename; a dedicated bootstrap migration is required');
 if(config.engine&&(!base.entries.has(config.engine)||!updated.entries.has(config.engine)))throw Error('The supported engine must be in base.apk. Split-engine installations require a future split-aware patcher.');
 for(const lib of config.libraries){const path='lib/arm64-v8a/'+lib;if(!base.entries.has(path)||!updated.entries.has(path))throw Error(`Native payload missing from base APK: ${path}`);}
 const owned=name=>name===loader||config.libraries.some(lib=>name==='lib/arm64-v8a/'+lib)||config.asset.test(name);
 const ignored=name=>signatureEntry(name)||name.endsWith('/')||name==='assets/vrmods-hub/revision.json';
 const names=[...new Set([...base.entries.keys(),...updated.entries.keys()])].filter(name=>!ignored(name)).sort();
 const entries=[],files=[],checks=[];let payloadBytes=0,engineSha256='';
 for(const name of names){
  const previous=base.entries.get(name),next=updated.entries.get(name);
  if(!next)throw Error(`APK entry was removed; deletion is unsupported: ${name}`);
  const before=previous?await entryHash(base,name):'absent',after=await entryHash(updated,name);
  if(name===config.engine){engineSha256=before;if(!config.engines.includes(before)||after!==before)throw Error('Unsupported or changed retail engine profile');}
  if(before===after){if(name==='AndroidManifest.xml'||name===config.engine||owned(name)||/^classes(?:[2-9]|[1-9][0-9]+)?\.dex$/.test(name))checks.push({path:name,sha256:before,size:previous.size});continue;}
  if(!owned(name))throw Error(`Changed entry is not an owned mod payload: ${name}`);
  if(next.size<1||next.size>256*1024*1024||(payloadBytes+=next.size)>256*1024*1024)throw Error('Mod payload exceeds bounded pack limit');
  const bytes=await entryBytes(updated,name),source=`files/${String(entries.length).padStart(4,'0')}.bin`;
  entries.push({path:name,source,beforeSha256:before,sha256:after,size:bytes.length});files.push({name:source,bytes});
 }
 if(!entries.length)throw Error('No mod payload changes found');
 if(!checks.some(check=>check.path==='AndroidManifest.xml'))throw Error('Manifest must remain unchanged for this update mode');
 let buildId=args['build-id'];
 if(args.mod==='rdr1'&&updated.entries.has('assets/rdrvr/build.json')){const info=JSON.parse((await entryBytes(updated,'assets/rdrvr/build.json',16384)).toString('utf8'));if(info.package!==baseIdentity.packageName||String(info.versionCode)!==String(baseIdentity.versionCode)||info.modVersion!==args.version||info.engineSha256?.toLowerCase()!==engineSha256)throw Error('RDR build metadata disagrees with pack identity/profile');buildId=buildId||info.buildId;}
 buildId=buildId||sha(Buffer.from(JSON.stringify(entries.map(({path,sha256})=>({path,sha256})))));if(!/^[a-f0-9]{64}$/i.test(buildId))throw Error('Build ID must be a SHA-256 identity');
 const privateKey=createPrivateKey(await readFile(resolve(args.key||resolve(root,'.local/mod-authority.pem'))));if(privateKey.asymmetricKeyType!=='rsa'||privateKey.asymmetricKeyDetails.modulusLength<3072)throw Error('Author key must be RSA with at least 3072 bits');
 const publicKey=createPublicKey(privateKey).export({format:'der',type:'spki'}).toString('base64');
 const trust=JSON.parse(await readFile(resolve(args.trust||resolve(root,'app/src/main/assets/mod-authorities.json')),'utf8'));
 const matching=(trust.keys||[]).filter(key=>key.publicKey===publicKey&&(!args['key-id']||key.id===args['key-id']));if(matching.length!==1)throw Error('Author key is not uniquely pinned in the selected public trust file');
 const manifest={schemaVersion:1,keyId:matching[0].id,modId:args.mod,packageName:baseIdentity.packageName,version:args.version,buildId:buildId.toLowerCase(),sequence,baseVersionCode:baseIdentity.versionCode,abi:'arm64-v8a',checks,entries};
 if(engineSha256)manifest.engineSha256=engineSha256;
 const encoded=Buffer.from(JSON.stringify(manifest)+'\n'),signature=sign('RSA-SHA256',encoded,privateKey);
 if(entries.length>64||checks.length>128||encoded.length>128*1024||payloadBytes+encoded.length+signature.length>256*1024*1024)throw Error('Pack exceeds Android runtime manifest/entry/payload limits');
 await writeZip(resolve(args.out),[{name:'manifest.json',bytes:encoded},{name:'manifest.sig',bytes:signature},...files]);
 return {path:resolve(args.out),modId:args.mod,version:args.version,sequence,changedEntries:entries.length,payloadBytes,manifestSha256:sha(encoded),keyId:matching[0].id};
}

// ---------------------------------------------------------------- schema 2: game-build recipe signing
// docs/GAME-BUILD-PACK.md sections 1, 2, 3 (cross-checks) and 6. Mirrors Java org.vrmods.hub.build.RecipePack.
export const GAME_BUILD={modId:'rdr1',packageName:'com.rockstargames.rdr',abi:'arm64-v8a',refusedPackages:['com.netflix.NGP.Kamo']};
const HEX64=/^[0-9a-f]{64}$/,VERSION=/^[0-9][A-Za-z0-9._-]{0,63}$/,VARIANT=/^variant-[0-9]{1,3}$/,SPLIT=/^[A-Za-z0-9_]{1,32}$/,KEY_ID=/^[A-Za-z0-9._-]{1,80}$/,CRC=/^[0-9a-f]{8}$/;
const MiB=1024*1024,MAX_ZIP32=0xfffffffe,BUILD_JSON='assets/rdrvr/build.json',REVISION_JSON='assets/vrmods-hub/revision.json';
const OWNED_FIXED=['lib/arm64-v8a/librdrvr.so','lib/arm64-v8a/libVkLayer_RDR2_raw_worker28.so','lib/arm64-v8a/libopenxr_loader.so','classes4.dex'];
/** Saves the Hub adds to a base it builds (flow c1, GAME-BUILD-PACK.md section 14): never a payload entry. */
export const HUB_RESERVED='assets/rdrvr/save-import/';
export function hubReserved(path){return typeof path==='string'&&path.startsWith(HUB_RESERVED);}
export function gameBuildOwnedPath(path){return safePath(path)&&(OWNED_FIXED.includes(path)||(path.startsWith('assets/rdrvr/')&&path.length>'assets/rdrvr/'.length)||/^assets\/licenses\/[A-Za-z0-9._-]{1,64}\.txt$/.test(path));}
export function gameBuildAssetName(version,packageName,engineVariant){return `VRMods-${GAME_BUILD.modId}-${version}-${packageName}-${engineVariant}.vrmod`;}
const validSource=name=>typeof name==='string'&&/^files\/[A-Za-z0-9._-]{1,64}$/.test(name)&&!['files/.','files/..'].includes(name);
function fail(what){throw Error(`Invalid game-build manifest: ${what}`);}
function obj(value,what){if(value===null||typeof value!=='object'||Array.isArray(value))fail(`${what} must be an object`);return value;}
function arr(value,what){if(!Array.isArray(value))fail(`${what} must be an array`);return value;}
function keys(value,required,what){obj(value,what);for(const key of required)if(!Object.hasOwn(value,key))fail(`${what}.${key} missing`);for(const key of Object.keys(value))if(!required.includes(key))fail(`unknown field ${what}.${key}`);}
const int=(value,what,min,max)=>{if(!Number.isSafeInteger(value)||value<min||value>max)fail(`${what} must be an integer in ${min}..${max}`);return value;};
const hex=(value,what)=>{if(typeof value!=='string'||!HEX64.test(value))fail(`${what} must be 64 lowercase hex characters`);return value;};
const str=(value,what,pattern)=>{if(typeof value!=='string'||(pattern&&!pattern.test(value)))fail(`${what} is invalid`);return value;};
function fileRef(value,what,max){keys(value,['sha256','size','source'],what);if(!validSource(value.source))fail(`${what}.source is invalid`);hex(value.sha256,`${what}.sha256`);int(value.size,`${what}.size`,1,max);return value;}
const strictlySorted=list=>list.every((item,i)=>i===0||list[i-1]<item);

/** Section 2.2 field validation. signed=false is the kit recipe (no keyId/sequence). Returns every source reference. */
export function validateGameBuildManifest(m,{signed}){
 const top=['abi','baseVersionCode','buildId','engine','engineVariant','entries','gameContent','kind','manifest','minHubVersionCode','modId','packageName','schemaVersion','splits','stockSignerSha256','version'];
 if(m&&typeof m==='object'&&GAME_BUILD.refusedPackages.includes(m.packageName))throw Error('Netflix RDR (com.netflix.NGP.Kamo, variant-2) is refused: no game-build payload exists for it');
 keys(m,signed?[...top,'keyId','sequence']:top,'manifest');
 if(m.schemaVersion!==2||m.kind!=='game-build'||m.modId!==GAME_BUILD.modId||m.packageName!==GAME_BUILD.packageName||m.abi!==GAME_BUILD.abi)fail('schemaVersion/kind/modId/packageName/abi');
 if(signed){str(m.keyId,'keyId',KEY_ID);int(m.sequence,'sequence',1,Number.MAX_SAFE_INTEGER);}
 str(m.version,'version (no "+"; it is part of the asset name)',VERSION);hex(m.buildId,'buildId');int(m.minHubVersionCode,'minHubVersionCode',1,Number.MAX_SAFE_INTEGER);int(m.baseVersionCode,'baseVersionCode',1,Number.MAX_SAFE_INTEGER);str(m.engineVariant,'engineVariant',VARIANT);
 keys(m.engine,['path','sha256','size'],'engine');if(!safePath(m.engine.path))fail('engine.path');hex(m.engine.sha256,'engine.sha256');int(m.engine.size,'engine.size',1,MAX_ZIP32);
 arr(m.stockSignerSha256,'stockSignerSha256');if(m.stockSignerSha256.length<1||m.stockSignerSha256.length>4||new Set(m.stockSignerSha256).size!==m.stockSignerSha256.length)fail('stockSignerSha256 must hold 1..4 unique hashes');m.stockSignerSha256.forEach((v,i)=>hex(v,`stockSignerSha256[${i}]`));
 arr(m.splits,'splits');if(m.splits.length>15||!m.splits.every(v=>typeof v==='string'&&SPLIT.test(v)&&v!=='base')||!strictlySorted(m.splits))fail('splits must be 0..15 unique sorted split names');
 const sources=[fileRef(m.gameContent,'gameContent',4*MiB).source];
 keys(m.manifest,['acceptInstalled','deltas','sha256','size'],'manifest.manifest');hex(m.manifest.sha256,'manifest.sha256');int(m.manifest.size,'manifest.size',1,MiB);
 arr(m.manifest.acceptInstalled,'manifest.acceptInstalled');if(m.manifest.acceptInstalled.length>16)fail('manifest.acceptInstalled');m.manifest.acceptInstalled.forEach((v,i)=>hex(v,`manifest.acceptInstalled[${i}]`));if(!strictlySorted(m.manifest.acceptInstalled))fail('manifest.acceptInstalled must be sorted and unique');
 arr(m.manifest.deltas,'manifest.deltas');if(m.manifest.deltas.length>16)fail('manifest.deltas');
 m.manifest.deltas.forEach((d,i)=>{keys(d,['fromSha256','sha256','size','source'],`manifest.deltas[${i}]`);hex(d.fromSha256,`manifest.deltas[${i}].fromSha256`);fileRef({sha256:d.sha256,size:d.size,source:d.source},`manifest.deltas[${i}]`,MiB);sources.push(d.source);});
 if(!strictlySorted(m.manifest.deltas.map(d=>d.fromSha256)))fail('manifest.deltas must be sorted by fromSha256 and unique');
 arr(m.entries,'entries');if(m.entries.length<1||m.entries.length>64)fail('entries must hold 1..64 items');const paths=new Set();
 m.entries.forEach((e,i)=>{const what=`entries[${i}]`,filled=obj(e,what)&&(Object.hasOwn(e,'fill')||Object.hasOwn(e,'sourceSha256'));
  keys(e,filled?['fill','method','path','sha256','size','source','sourceSha256']:['method','path','sha256','size','source'],what);
  if(typeof e.path!=='string'||!gameBuildOwnedPath(e.path)||paths.has(e.path))fail(`${what}.path is not an rdr1 payload path or is duplicated: ${e.path}`);
  if(hubReserved(e.path))fail(`${what}.path ${e.path} is reserved for saves added by the Hub`);paths.add(e.path);
  hex(e.sha256,`${what}.sha256`);int(e.size,`${what}.size`,1,256*MiB);if(e.method!==(e.path.endsWith('.so')?'stored':'deflated'))fail(`${what}.method must be ${e.path.endsWith('.so')?'stored':'deflated'}`);
  if(!validSource(e.source))fail(`${what}.source`);sources.push(e.source);
  if(filled){hex(e.sourceSha256,`${what}.sourceSha256`);sources.push(fileRef(e.fill,`${what}.fill`,4*MiB).source);}
 });
 if(!paths.has(BUILD_JSON))fail(`entries must include ${BUILD_JSON}`);
 if(new Set(sources).size!==sources.length)fail('a files/* member is referenced twice');
 return sources;
}

/** Section 3 cross-checks of a parsed game-content.json against the manifest (same rules as RecipePack.checkGameContent). */
export function checkGameContent(gc,m){
 keys(gc,['apks','baseVersionCode','formatVersion','packageName'],'game-content');
 if(gc.formatVersion!==1||gc.packageName!==m.packageName||gc.baseVersionCode!==m.baseVersionCode)fail('game-content identity');
 arr(gc.apks,'game-content.apks');if(gc.apks.length<1||gc.apks.length>16)fail('game-content.apks count');
 const listed=new Set(),splits=[];let total=0,engineOk=false;
 gc.apks.forEach((apk,i)=>{
  keys(apk,['drop','entries','split'],`game-content.apks[${i}]`);const base=i===0;
  if(base?apk.split!=='base':(typeof apk.split!=='string'||!SPLIT.test(apk.split)||apk.split==='base'||(splits.length&&splits[splits.length-1]>=apk.split)))fail('game-content split order (base first, then sorted splits)');if(!base)splits.push(apk.split);
  const names=new Set();
  for(const name of arr(apk.drop,'drop')){if(typeof name!=='string'||!safePath(name)||names.has(name)||!(/^META-INF\/[^/]+\.(SF|RSA|DSA|EC|MF)$/.test(name)||name==='stamp-cert-sha256'))fail(`game-content drop ${name}`);names.add(name);if(base)listed.add(name);}
  arr(apk.entries,'entries');if(apk.entries.length>50000||(total+=apk.entries.length)>100000)fail('game-content has too many entries');
  for(const e of apk.entries){keys(e,['crc32','csize','method','name','rawSha256','size'],'game-content entry');
   if(typeof e.name!=='string'||!safePath(e.name)||names.has(e.name)||![0,8].includes(e.method)||typeof e.crc32!=='string'||!CRC.test(e.crc32)||typeof e.rawSha256!=='string'||!HEX64.test(e.rawSha256)||!Number.isSafeInteger(e.csize)||e.csize<0||e.csize>MAX_ZIP32||!Number.isSafeInteger(e.size)||e.size<0||e.size>MAX_ZIP32||(e.method===0&&e.csize!==e.size))fail(`game-content entry ${e.name}`);
   names.add(e.name);
   if(base&&e.name==='AndroidManifest.xml')fail('game-content must not list the base AndroidManifest.xml');
   if(base&&(gameBuildOwnedPath(e.name)||e.name===REVISION_JSON))fail(`game-content keeps a payload path: ${e.name}`);
   if(base&&e.name===m.engine.path)engineOk=e.method===0&&e.size===m.engine.size&&e.rawSha256===m.engine.sha256;
   if(base)listed.add(e.name);}
 });
 if(JSON.stringify(splits)!==JSON.stringify(m.splits))fail('game-content split set differs from manifest splits');
 if(!engineOk)fail('game-content engine entry must be STORED with the manifest engine size and sha256');
 for(const e of m.entries)if(listed.has(e.path))fail(`payload path is listed in game-content: ${e.path}`);
}

/** Section 2.2 build.json agreement. */
export function checkBuildJson(bytes,m){
 let info;try{info=JSON.parse(bytes.toString('utf8'));}catch{fail('build.json is not JSON');}
 if(!info||info.package!==m.packageName||String(info.versionCode)!==String(m.baseVersionCode)||info.modVersion!==m.version||info.buildId!==m.buildId||String(info.engineSha256||'').toLowerCase()!==m.engine.sha256)fail('build.json disagrees with the manifest (package, versionCode, modVersion, buildId, engineSha256)');
}

/** Signs the unsigned kit recipe directory (manifest.json + files/*) into OUTDIR/<asset name>. */
export async function signRecipe(args){
 const recipe=resolve(args.recipe),outDir=resolve(args.out);
 const sequence=args.sequence===undefined?Date.now():Number(args.sequence);if(!/^[0-9]+$/.test(String(args.sequence??sequence))||!Number.isSafeInteger(sequence)||sequence<1)throw Error('Sequence must be a positive safe integer');
 const raw=await readFile(resolve(recipe,'manifest.json'));if(raw.length>128*1024)throw Error('Recipe manifest exceeds 128 KiB');
 const unsigned=parseCanonicalJson(raw,'Recipe manifest.json');
 if(unsigned&&typeof unsigned==='object'&&(Object.hasOwn(unsigned,'keyId')||Object.hasOwn(unsigned,'sequence')))throw Error('Recipe manifest must not contain keyId or sequence; the signer adds them');
 const sources=validateGameBuildManifest(unsigned,{signed:false});
 const listing=await readdir(resolve(recipe,'files'),{withFileTypes:true});
 const present=new Set();for(const item of listing){if(!item.isFile())throw Error(`Recipe files/ may hold regular files only: ${item.name}`);present.add('files/'+item.name);}
 for(const name of present)if(!sources.includes(name))throw Error(`Unreferenced recipe file: ${name}`);
 for(const name of sources)if(!present.has(name))throw Error(`Missing recipe file: ${name}`);
 if(sources.length+2>128)throw Error('Pack would exceed 128 members');
 const bytes=new Map();let total=0;
 for(const name of sources){const data=await readFile(resolve(recipe,name));total+=data.length;if(total>256*MiB)throw Error('Pack payload exceeds 256 MiB');bytes.set(name,data);}
 const expectFile=(ref,what,hash=ref.sha256)=>{const data=bytes.get(ref.source);if(data.length!==ref.size||sha(data)!==hash)throw Error(`Recipe file hash/size mismatch: ${what} (${ref.source})`);return data;};
 const gc=parseCanonicalJson(expectFile(unsigned.gameContent,'gameContent'),'game-content.json');
 unsigned.manifest.deltas.forEach((d,i)=>expectFile(d,`manifest.deltas[${i}]`));
 for(const e of unsigned.entries){expectFile({source:e.source,size:e.size},e.path,e.fill?e.sourceSha256:e.sha256);if(e.fill)expectFile(e.fill,`${e.path} fill`);}
 checkGameContent(gc,unsigned);
 const buildEntry=unsigned.entries.find(e=>e.path===BUILD_JSON);if(buildEntry.fill)throw Error('build.json must not carry a fill map');checkBuildJson(bytes.get(buildEntry.source),unsigned);
 const privateKey=createPrivateKey(await readFile(resolve(args.key||resolve(root,'.local/mod-authority.pem'))));if(privateKey.asymmetricKeyType!=='rsa'||privateKey.asymmetricKeyDetails.modulusLength<3072)throw Error('Author key must be RSA with at least 3072 bits');
 const publicKey=createPublicKey(privateKey).export({format:'der',type:'spki'}).toString('base64');
 const trust=JSON.parse(await readFile(resolve(args.trust||resolve(root,'app/src/main/assets/mod-authorities.json')),'utf8'));
 const matching=(trust.keys||[]).filter(key=>key.publicKey===publicKey&&(!args['key-id']||key.id===args['key-id']));if(matching.length!==1)throw Error('Author key is not uniquely pinned in the selected public trust file');
 const manifest={...unsigned,keyId:matching[0].id,sequence};
 validateGameBuildManifest(manifest,{signed:true});
 const encoded=canonicalJson(manifest);if(encoded.length>128*1024)throw Error('Signed manifest exceeds 128 KiB');
 const signature=sign('RSA-SHA256',encoded,privateKey);if(signature.length>8192||!verify('RSA-SHA256',encoded,createPublicKey(privateKey),signature))throw Error('Signature self-check failed');
 const assetName=gameBuildAssetName(manifest.version,manifest.packageName,manifest.engineVariant),path=resolve(outDir,assetName);
 await writeZip(path,[{name:'manifest.json',bytes:encoded},{name:'manifest.sig',bytes:signature},...sources.map(name=>({name,bytes:bytes.get(name)}))]);
 return {path,assetName,modId:manifest.modId,version:manifest.version,packageName:manifest.packageName,engineVariant:manifest.engineVariant,buildId:manifest.buildId,sequence,keyId:manifest.keyId,members:sources.length+2,payloadBytes:total,manifestSha256:sha(encoded)};
}

if(process.argv[1]&&resolve(process.argv[1])===fileURLToPath(import.meta.url))try{const args=argsFor(process.argv.slice(2));console.log(JSON.stringify(args.recipe?await signRecipe(args):await createPack(args),null,2));}catch(error){console.error(`Pack creation failed: ${error.message}`);process.exitCode=1;}
