import {generateKeyPairSync, createHash} from 'node:crypto';
import {readFile, writeFile, mkdir, access} from 'node:fs/promises';
import {dirname, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';

const root=resolve(dirname(fileURLToPath(import.meta.url)),'..');
function argumentsFor(argv){const result={};for(let i=0;i<argv.length;i+=2){if(!/^--(key|trust|id)$/.test(argv[i])||!argv[i+1])throw Error('Usage: node tools/init-mod-authority.mjs [--key PATH] [--trust PATH] [--id ID]');result[argv[i].slice(2)]=argv[i+1];}return result;}
try{
 const args=argumentsFor(process.argv.slice(2)),keyPath=resolve(args.key||resolve(root,'.local/mod-authority.pem')),trustPath=resolve(args.trust||resolve(root,'app/src/main/assets/mod-authorities.json'));
 try{await access(keyPath);throw Error('Private key already exists; refusing to replace it. Keep the existing authority.');}catch(error){if(error.code!=='ENOENT')throw error;}
 let trust={keys:[]};try{trust=JSON.parse(await readFile(trustPath,'utf8'));}catch(error){if(error.code!=='ENOENT')throw error;}if(!Array.isArray(trust.keys))throw Error('Invalid authority trust file');
 const pair=generateKeyPairSync('rsa',{modulusLength:3072,publicKeyEncoding:{type:'spki',format:'der'},privateKeyEncoding:{type:'pkcs8',format:'pem'}});
 const fingerprint=createHash('sha256').update(pair.publicKey).digest('hex'),id=args.id||`local-${fingerprint.slice(0,16)}`;
 if(!/^[A-Za-z0-9._-]{1,80}$/.test(id)||trust.keys.some(key=>key.id===id))throw Error('Invalid or duplicate authority ID');
 await mkdir(dirname(keyPath),{recursive:true});await mkdir(dirname(trustPath),{recursive:true});
 await writeFile(keyPath,pair.privateKey,{flag:'wx',mode:0o600});
 trust.keys.push({id,publicKey:pair.publicKey.toString('base64')});await writeFile(trustPath,JSON.stringify(trust,null,2)+'\n');
 console.log(`Created authority ${id}\nPublic key SHA-256: ${fingerprint}\nPrivate key: ${keyPath}\nPublic trust file: ${trustPath}\nRebuild the hub with the public trust file before distributing packs.`);
}catch(error){console.error(`Authority initialization failed: ${error.message}`);process.exitCode=1;}
