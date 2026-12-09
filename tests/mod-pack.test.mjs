import assert from 'node:assert/strict';
import {mkdtemp, mkdir, readFile, writeFile} from 'node:fs/promises';
import {resolve} from 'node:path';
import {spawnSync} from 'node:child_process';
import {createPublicKey, verify, createHash} from 'node:crypto';
import {existsSync} from 'node:fs';
import {readZip, entryBytes, writeZip, apkIdentity, crc32, canonicalJson, parseCanonicalJson} from '../tools/lib/mod-pack-zip.mjs';
import {createPack, signRecipe, argsFor} from '../tools/create-mod-pack.mjs';

await mkdir('work',{recursive:true});const work=await mkdtemp(resolve('work/mod-pack-test-'));let checks=0;
function check(value,message){assert.ok(value,message);checks++;}
function manifest(versionCode=2){
 const strings=['manifest','package','versionCode','org.vrmods.hub.fixture','versionName','2.0'];
 const data=strings.map(text=>{const bytes=Buffer.from(text);return Buffer.concat([Buffer.from([text.length,bytes.length]),bytes,Buffer.from([0])]);}),poolSize=28+strings.length*4+data.reduce((sum,b)=>sum+b.length,0),pool=Buffer.alloc(poolSize);
 pool.writeUInt16LE(1,0);pool.writeUInt16LE(28,2);pool.writeUInt32LE(poolSize,4);pool.writeUInt32LE(strings.length,8);pool.writeUInt32LE(256,16);pool.writeUInt32LE(28+strings.length*4,20);let cursor=0;data.forEach((bytes,n)=>{pool.writeUInt32LE(cursor,28+n*4);bytes.copy(pool,28+strings.length*4+cursor);cursor+=bytes.length;});
 const node=Buffer.alloc(96);node.writeUInt16LE(0x0102,0);node.writeUInt16LE(16,2);node.writeUInt32LE(node.length,4);node.writeUInt32LE(0xffffffff,12);node.writeUInt32LE(0xffffffff,16);node.writeUInt32LE(0,20);node.writeUInt16LE(20,24);node.writeUInt16LE(20,26);node.writeUInt16LE(3,28);
 [[1,3,3,3],[2,0xffffffff,16,versionCode],[4,5,3,5]].forEach(([name,raw,type,value],n)=>{const at=36+n*20;node.writeUInt32LE(0xffffffff,at);node.writeUInt32LE(name,at+4);node.writeUInt32LE(raw,at+8);node.writeUInt16LE(8,at+12);node[at+15]=type;node.writeUInt32LE(value,at+16);});
 const header=Buffer.alloc(8);header.writeUInt16LE(3);header.writeUInt16LE(8,2);header.writeUInt32LE(8+pool.length+node.length,4);return Buffer.concat([header,pool,node]);
}
const trust=resolve(work,'trust.json'),key=resolve(work,'authority.pem');
const initialized=spawnSync(process.execPath,['tools/init-mod-authority.mjs','--key',key,'--trust',trust,'--id','fixture-authority'],{encoding:'utf8'});check(initialized.status===0,initialized.stderr);
const retry=spawnSync(process.execPath,['tools/init-mod-authority.mjs','--key',key,'--trust',trust],{encoding:'utf8'});check(retry.status!==0,'Existing key is never overwritten');
const common=[{name:'AndroidManifest.xml',bytes:manifest()},{name:'classes.dex',bytes:Buffer.from('unchanged fixture code')},{name:'resources.arsc',bytes:Buffer.from('unchanged fixture resources')}];
const old=Buffer.from('{"modVersion":"1.0"}\n'),next=Buffer.from('{"modVersion":"1.1"}\n');
const base=resolve(work,'base.apk'),updated=resolve(work,'updated.apk');await writeZip(base,[...common,{name:'assets/rdrvr/build.json',bytes:old}]);await writeZip(updated,[...common,{name:'assets/rdrvr/build.json',bytes:next}]);
check(apkIdentity(manifest()).versionCode===2,'Compiled manifest parsed');check(crc32(Buffer.from('123456789'))===0xcbf43926,'Standard CRC vector');
const args={base,updated,mod:'smoke-fixture',version:'1.1',out:resolve(work,'fixture.vrmod'),key,trust,sequence:'12',testFixture:true};
const result=await createPack(args);check(result.changedEntries===1,'Exactly one owned changed entry');
const zip=await readZip(args.out),raw=await entryBytes(zip,'manifest.json'),signature=await entryBytes(zip,'manifest.sig'),info=JSON.parse(raw),pin=JSON.parse(await readFile(trust,'utf8')).keys[0];
const pub=createPublicKey({key:Buffer.from(pin.publicKey,'base64'),format:'der',type:'spki'});
check(verify('RSA-SHA256',raw,pub,signature),'Exact manifest signature valid');check(!verify('RSA-SHA256',Buffer.concat([raw,Buffer.from(' ')]),pub,signature),'Manifest tamper rejected');
check(info.checks.some(row=>row.path==='AndroidManifest.xml')&&info.checks.some(row=>row.path==='classes.dex'),'Unchanged manifest/game code checks included');
check(info.entries[0].beforeSha256===createHash('sha256').update(old).digest('hex'),'Existing payload hash constrained');
check((await entryBytes(zip,info.entries[0].source)).equals(next),'Only intended new bytes included');check(zip.entries.size===3,'No wholesale APK/game payload in pack');
await assert.rejects(createPack({...args,out:resolve(work,'bad-fixture.vrmod'),testFixture:false}),/Supported mods/);checks++;
await assert.rejects(createPack({...args,out:resolve(work,'bad-sequence.vrmod'),sequence:'0'}),/Sequence/);checks++;
const changedManifest=resolve(work,'changed-manifest.apk');await writeZip(changedManifest,[{name:'AndroidManifest.xml',bytes:manifest(3)},...common.slice(1),{name:'assets/rdrvr/build.json',bytes:next}]);await assert.rejects(createPack({...args,updated:changedManifest,out:resolve(work,'bad-version.vrmod')}),/version mismatch/);checks++;
const changedCode=resolve(work,'changed-code.apk');await writeZip(changedCode,[common[0],{name:'classes.dex',bytes:Buffer.from('unowned code changed')},common[2],{name:'assets/rdrvr/build.json',bytes:next}]);await assert.rejects(createPack({...args,updated:changedCode,out:resolve(work,'bad-code.vrmod')}),/not an owned mod payload/);checks++;
const damaged=resolve(work,'truncated.zip');await writeFile(damaged,(await readFile(base)).subarray(0,50));await assert.rejects(readZip(damaged),/end record/);checks++;
await assert.rejects(writeZip(resolve(work,'bad-path.zip'),[{name:'../outside',bytes:Buffer.from('no')}]),/Invalid/);checks++;

// ---------------------------------------------------------------- schema 2: canonical JSON + recipe signing (docs/GAME-BUILD-PACK.md)
check(canonicalJson({z:1,a:{y:true,B:'q"\\'},m:[3,'s',false]}).toString()==='{"a":{"B":"q\\"\\\\","y":true},"m":[3,"s",false],"z":1}\n','Canonical JSON: sorted keys, minimal escapes, one newline');
for(const bad of [null,-1,1.5,2**53,'caf\u00e9','tab\t',{k:undefined}])assert.throws(()=>canonicalJson(bad)),checks++;
for(const bad of ['{"a":1}','{"b":1,"a":2}\n','{"a": 1}\n','{"a":1,"a":1}\n','{"a":"\\u0041"}\n','{"a":1.0}\n'])assert.throws(()=>parseCanonicalJson(Buffer.from(bad)),/canonical|JSON/),checks++;
const hex=bytes=>createHash('sha256').update(bytes).digest('hex');
async function makeRecipe(name,mutate=()=>{}){
 const dir=resolve(work,name,'recipe');await mkdir(resolve(dir,'files'),{recursive:true});
 const r={engine:Buffer.from('stock engine bytes'),holed:Buffer.from('rdrvr holed XXXX tail'),filled:Buffer.from('rdrvr holed CODE tail'),dex:Buffer.from('classes4 dex bytes'),oldManifest:Buffer.from('old manifest'),newManifest:Buffer.from('new manifest!'),delta:Buffer.from('VRMD delta bytes'),version:'0.3.0',buildId:hex(Buffer.from('build')),extraFiles:{},extraBase:null,packageName:'com.rockstargames.rdr'};
 r.fill=canonicalJson({formatVersion:1,ranges:[{dst:[12],id:'R1',length:4,sha256:hex(Buffer.from('CODE')),vaddr:4096}]});
 mutate(r,'pre');
 r.build=r.build||Buffer.from(JSON.stringify({modVersion:r.version,buildId:r.buildId,package:'com.rockstargames.rdr',versionCode:'63226194',engineSha256:hex(r.engine)}));
 const baseEntries=[{crc32:'806ae375',csize:r.engine.length,method:0,name:'lib/arm64-v8a/librdr.so',rawSha256:hex(r.engine),size:r.engine.length},{crc32:'00000001',csize:5,method:8,name:'classes.dex',rawSha256:hex(Buffer.from([1])),size:9}];
 if(r.extraBase)baseEntries.push({crc32:'00000002',csize:5,method:8,name:r.extraBase,rawSha256:hex(Buffer.from([2])),size:9});
 const gc=canonicalJson({formatVersion:1,packageName:'com.rockstargames.rdr',baseVersionCode:63226194,apks:[{split:'base',drop:['META-INF/CERT.RSA','META-INF/CERT.SF','META-INF/MANIFEST.MF'],entries:baseEntries},{split:'data0',drop:['stamp-cert-sha256'],entries:[{crc32:'00000003',csize:7,method:8,name:'AndroidManifest.xml',rawSha256:hex(Buffer.from([3])),size:20}]}]});
 const deltaName=`manifest-${hex(r.oldManifest).slice(0,8)}.delta`;
 r.files={'game-content.json':gc,[deltaName]:r.delta,'0000.bin':r.holed,'0000.fill.json':r.fill,'0001.bin':r.dex,'0002.bin':r.build,...r.extraFiles};
 r.manifest={schemaVersion:2,kind:'game-build',modId:'rdr1',version:r.version,buildId:r.buildId,minHubVersionCode:300,packageName:r.packageName,baseVersionCode:63226194,abi:'arm64-v8a',engineVariant:'variant-1',
  engine:{path:'lib/arm64-v8a/librdr.so',sha256:hex(r.engine),size:r.engine.length},stockSignerSha256:[hex(Buffer.from('stock cert'))],splits:['data0'],
  gameContent:{source:'files/game-content.json',sha256:hex(gc),size:gc.length},
  manifest:{sha256:hex(r.newManifest),size:r.newManifest.length,acceptInstalled:[],deltas:[{fromSha256:hex(r.oldManifest),source:`files/${deltaName}`,sha256:hex(r.delta),size:r.delta.length}]},
  entries:[{path:'lib/arm64-v8a/librdrvr.so',source:'files/0000.bin',sha256:hex(r.filled),size:r.filled.length,method:'stored',sourceSha256:hex(r.holed),fill:{source:'files/0000.fill.json',sha256:hex(r.fill),size:r.fill.length}},
   {path:'classes4.dex',source:'files/0001.bin',sha256:hex(r.dex),size:r.dex.length,method:'deflated'},
   {path:'assets/rdrvr/build.json',source:'files/0002.bin',sha256:hex(r.build),size:r.build.length,method:'deflated'}]};
 mutate(r,'post');
 for(const [file,bytes] of Object.entries(r.files))await writeFile(resolve(dir,'files',file),bytes);
 await writeFile(resolve(dir,'manifest.json'),r.manifestBytes||canonicalJson(r.manifest));
 return dir;
}
const recipeArgs=async(name,mutate)=>({recipe:await makeRecipe(name,mutate),out:resolve(work,name,'out'),key,trust,sequence:'77'});
const good=await recipeArgs('recipe-good'),signed=await signRecipe(good);
check(signed.assetName==='VRMods-rdr1-0.3.0-com.rockstargames.rdr-variant-1.vrmod'&&signed.path===resolve(good.out,signed.assetName),'Asset name from version/package/variant');
check(signed.keyId==='fixture-authority'&&signed.sequence===77&&signed.members===8,'Signer adds keyId and sequence; 6 files + manifest + signature');
const pack2=await readZip(signed.path),raw2=await entryBytes(pack2,'manifest.json'),sig2=await entryBytes(pack2,'manifest.sig'),m2=parseCanonicalJson(raw2,'signed manifest');
check(verify('RSA-SHA256',raw2,pub,sig2),'Schema-2 manifest signature valid');check(m2.keyId==='fixture-authority'&&m2.sequence===77&&m2.schemaVersion===2,'Signed manifest identity');
check([...pack2.entries.keys()].sort().join(',')==='files/0000.bin,files/0000.fill.json,files/0001.bin,files/0002.bin,files/game-content.json,files/manifest-'+hex(Buffer.from('old manifest')).slice(0,8)+'.delta,manifest.json,manifest.sig','Exact member set');
check((await entryBytes(pack2,'files/0000.bin')).equals(Buffer.from('rdrvr holed XXXX tail')),'Holed bytes shipped, not the filled bytes');
await assert.rejects(signRecipe(good),/EEXIST|exist/);checks++;
const refuses=async(name,mutate,pattern)=>{await assert.rejects(signRecipe(await recipeArgs(name,mutate)),pattern);checks++;};
await refuses('recipe-keyid',(r,phase)=>{if(phase==='post')r.manifest.keyId='fixture-authority';},/keyId or sequence/);
await refuses('recipe-pretty',(r,phase)=>{if(phase==='post')r.manifestBytes=Buffer.from(JSON.stringify(r.manifest,null,1)+'\n');},/not canonical/);
await refuses('recipe-unreferenced',(r,phase)=>{if(phase==='pre')r.extraFiles={'stray.bin':Buffer.from('x')};},/Unreferenced recipe file/);
await refuses('recipe-hash',(r,phase)=>{if(phase==='post')r.files['0001.bin']=Buffer.from('classes4 dex bytez');},/hash\/size mismatch/);
await refuses('recipe-buildjson',(r,phase)=>{if(phase==='pre')r.build=Buffer.from(JSON.stringify({modVersion:'0.2.9',buildId:r.buildId,package:'com.rockstargames.rdr',versionCode:'63226194',engineSha256:hex(r.engine)}));},/build\.json disagrees/);
await refuses('recipe-netflix',(r,phase)=>{if(phase==='post')r.manifest.packageName='com.netflix.NGP.Kamo';},/Netflix/);
await refuses('recipe-plus',(r,phase)=>{if(phase==='pre')r.version='0.3.0+local';},/version/);
await refuses('recipe-collision',(r,phase)=>{if(phase==='pre')r.extraBase='classes4.dex';},/payload path/);
await refuses('recipe-method',(r,phase)=>{if(phase==='post')r.manifest.entries[0].method='deflated';},/method/);
await refuses('recipe-unowned',(r,phase)=>{if(phase==='post')r.manifest.entries[1].path='classes.dex';},/rdr1 payload path/);
await refuses('recipe-hub-reserved',(r,phase)=>{if(phase==='post')r.manifest.entries[1].path='assets/rdrvr/save-import/x.SAV';},/reserved for saves added by the Hub/);
await assert.rejects(signRecipe({...(await recipeArgs('recipe-seq0')),sequence:'0'}),/Sequence/);checks++;
assert.throws(()=>argsFor(['--recipe','x','--out','y','--base','z']),/not used with --recipe/);checks++;
assert.throws(()=>argsFor(['--recipe','x']),/Missing --out/);checks++;
check(argsFor(['--recipe','x','--out','y','--sequence','5']).recipe==='x','Recipe CLI arguments');

// Cross-language check: the Hub's Java validator (build/RecipePack) must accept the Node-signed pack. Skipped without a JDK.
const javaHome=[process.env.JAVA_HOME,'C:/Dev/android-toolchain/jdk21'].find(home=>home&&existsSync(resolve(home,'bin',process.platform==='win32'?'javac.exe':'javac')));
if(javaHome){
 const bin=name=>resolve(javaHome,'bin',process.platform==='win32'?name+'.exe':name),classes=resolve(work,'java-classes'),src='app/src/main/java/org/vrmods/hub/build/';
 const compiled=spawnSync(bin('javac'),['--release','17','-encoding','UTF-8','-d',classes,src+'Json.java',src+'RecipePack.java','app/src/main/java/org/vrmods/hub/personal/ModAuthority.java','tests/build/RecipePackTest.java'],{encoding:'utf8'});check(compiled.status===0,compiled.stderr);
 const authority=spawnSync(bin('java'),['-cp',classes,'RecipePackTest','authority',signed.path,trust,'app/src/main/assets/mod-authorities.json'],{encoding:'utf8'});check(authority.status===0&&/^AUTHORITY OK/m.test(authority.stdout),authority.stdout+authority.stderr);
 const verified=spawnSync(bin('java'),['-cp',classes,'RecipePackTest','verify',signed.path,trust,signed.assetName,'300'],{encoding:'utf8'});check(verified.status===0&&/^VERIFIED /m.test(verified.stdout),verified.stdout+verified.stderr);
 const tooOld=spawnSync(bin('java'),['-cp',classes,'RecipePackTest','verify',signed.path,trust,signed.assetName,'299'],{encoding:'utf8'});check(tooOld.status!==0&&/game\.hubTooOld/.test(tooOld.stderr+tooOld.stdout),'Java gate: minHubVersionCode');
}else console.log('SKIP Java cross-check (no JDK at JAVA_HOME or C:/Dev/android-toolchain/jdk21)');
console.log(`PASS ${checks} mod-pack publisher/ZIP/signature checks. Fixtures: ${work}`);
