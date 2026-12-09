import {open, mkdir} from 'node:fs/promises';
import {createReadStream} from 'node:fs';
import {dirname} from 'node:path';
import {createInflateRaw, deflateRawSync} from 'node:zlib';
import {createHash} from 'node:crypto';

const MAX_DIRECTORY=64*1024*1024, MAX_ENTRIES=50000;
const table=Uint32Array.from({length:256},(_,n)=>{for(let i=0;i<8;i++)n=(n&1)?0xedb88320^(n>>>1):n>>>1;return n>>>0;});
export function crc32(bytes, previous=0){let crc=previous^0xffffffff;for(const byte of bytes)crc=table[(crc^byte)&255]^(crc>>>8);return (crc^0xffffffff)>>>0;}
export function safePath(name){return typeof name==='string' && name.length>0 && name.length<512 && !name.includes('\\') && !name.includes('\0') && !name.startsWith('/') && !name.includes(':') && name.split('/').every(part=>part && part!=='.' && part!=='..');}
// Canonical JSON (docs/GAME-BUILD-PACK.md 2.1): printable-ASCII strings, unsigned safe integers, booleans,
// recursively byte-sorted keys, no whitespace, one trailing newline. Same bytes as Java build/Json.canonical.
function canonicalText(value,depth){
 if(depth>64)throw Error('Canonical JSON nesting too deep');
 if(typeof value==='string'){if(!/^[\x20-\x7e]*$/.test(value))throw Error('Canonical JSON strings must be printable ASCII');return JSON.stringify(value);}
 if(typeof value==='number'){if(!Number.isSafeInteger(value)||value<0||Object.is(value,-0))throw Error('Canonical JSON numbers must be unsigned safe integers');return String(value);}
 if(typeof value==='boolean')return String(value);
 if(Array.isArray(value))return '['+value.map(item=>canonicalText(item,depth+1)).join(',')+']';
 if(value!==null&&typeof value==='object'&&[Object.prototype,null].includes(Object.getPrototypeOf(value)))return '{'+Object.keys(value).sort().map(key=>{if(!/^[\x20-\x7e]*$/.test(key))throw Error('Canonical JSON keys must be printable ASCII');return JSON.stringify(key)+':'+canonicalText(value[key],depth+1);}).join(',')+'}';
 throw Error('Unsupported canonical JSON value');
}
export function canonicalJson(value){return Buffer.from(canonicalText(value,0)+'\n','ascii');}
export function parseCanonicalJson(bytes,what='JSON'){let value;try{value=JSON.parse(bytes.toString('utf8'));}catch(error){throw Error(`${what} is not valid JSON`);}let again;try{again=canonicalJson(value);}catch(error){throw Error(`${what} is not canonical: ${error.message}`);}if(!again.equals(bytes))throw Error(`${what} is not canonical JSON (sorted keys, no whitespace, one trailing newline, no duplicate keys)`);return value;}
export function signatureEntry(name){return /^META-INF\/(MANIFEST\.MF|[^/]+\.(SF|RSA|DSA|EC))$/i.test(name)||name==='stamp-cert-sha256';}
async function at(file,position,length){const result=Buffer.alloc(length);let done=0;while(done<length){const row=await file.read(result,done,length-done,position+done);if(!row.bytesRead)throw Error('Truncated ZIP');done+=row.bytesRead;}return result;}
async function writeAll(file,bytes){let done=0;while(done<bytes.length){const result=await file.write(bytes,done,bytes.length-done);if(!result.bytesWritten)throw Error('ZIP write made no progress');done+=result.bytesWritten;}}

export async function readZip(path){
 const file=await open(path,'r');
 try{
  const size=(await file.stat()).size;
  if(size<22||size>=0xffffffff)throw Error('Only ZIP32 APKs below 4 GiB are supported');
  const tail=await at(file,Math.max(0,size-65557),Math.min(size,65557));
  let eocd=-1;for(let i=tail.length-22;i>=0;i--)if(tail.readUInt32LE(i)===0x06054b50 && i+22+tail.readUInt16LE(i+20)===tail.length){eocd=i;break;}
  if(eocd<0)throw Error('ZIP end record missing');
  const count=tail.readUInt16LE(eocd+10), cdSize=tail.readUInt32LE(eocd+12), cdOffset=tail.readUInt32LE(eocd+16);
  if(tail.readUInt16LE(eocd+4)!==0||tail.readUInt16LE(eocd+6)!==0||tail.readUInt16LE(eocd+8)!==count||count===65535||count>MAX_ENTRIES||cdSize>MAX_DIRECTORY||cdOffset+cdSize>size-tail.length+eocd)throw Error('Unsupported ZIP directory');
  const cd=await at(file,cdOffset,cdSize), entries=new Map();let pos=0;
  for(let n=0;n<count;n++){
   if(pos+46>cd.length||cd.readUInt32LE(pos)!==0x02014b50)throw Error('Invalid ZIP central entry');
   const flags=cd.readUInt16LE(pos+8),method=cd.readUInt16LE(pos+10),crc=cd.readUInt32LE(pos+16),compressed=cd.readUInt32LE(pos+20),length=cd.readUInt32LE(pos+24),nameLength=cd.readUInt16LE(pos+28),extraLength=cd.readUInt16LE(pos+30),commentLength=cd.readUInt16LE(pos+32),offset=cd.readUInt32LE(pos+42);
   const end=pos+46+nameLength+extraLength+commentLength;
   if(end>cd.length||flags&1||![0,8].includes(method)||[compressed,length,offset].includes(0xffffffff)||cd.readUInt16LE(pos+34)!==0)throw Error('Unsupported ZIP entry');
   const nameBytes=cd.subarray(pos+46,pos+46+nameLength), name=nameBytes.toString('utf8');
   if(!nameBytes.equals(Buffer.from(name))||entries.has(name)||(!safePath(name)&&!(name.endsWith('/')&&safePath(name.slice(0,-1)))))throw Error('Unsafe or duplicate ZIP name');
   for(let extra=pos+46+nameLength;extra+4<=pos+46+nameLength+extraLength;){const type=cd.readUInt16LE(extra),len=cd.readUInt16LE(extra+2);if(type===1)throw Error('ZIP64 not supported');extra+=4+len;if(extra>pos+46+nameLength+extraLength)throw Error('Malformed ZIP extra');}
   const local=await at(file,offset,30);
   if(local.readUInt32LE(0)!==0x04034b50||local.readUInt16LE(6)!==flags||local.readUInt16LE(8)!==method)throw Error('ZIP header disagreement');
   if(!(flags&8)&&(local.readUInt32LE(14)!==crc||local.readUInt32LE(18)!==compressed||local.readUInt32LE(22)!==length))throw Error('ZIP size/CRC header disagreement');
   const localNameLength=local.readUInt16LE(26),localExtraLength=local.readUInt16LE(28);
   const localName=await at(file,offset+30,localNameLength);
   const start=offset+30+localNameLength+localExtraLength;
   if(!localName.equals(nameBytes)||start+compressed>cdOffset)throw Error('ZIP entry outside payload');
   let extentEnd=start+compressed;
   if(flags&8){const descriptor=await at(file,extentEnd,4);extentEnd+=descriptor.readUInt32LE(0)===0x08074b50?16:12;if(extentEnd>cdOffset)throw Error('Truncated ZIP descriptor');}
   entries.set(name,{name,method,crc,compressed,size:length,start,offset,extentEnd});pos=end;
  }
  if(pos!==cd.length)throw Error('Unexpected central-directory data');
  let previous=0;for(const entry of [...entries.values()].sort((a,b)=>a.offset-b.offset)){if(entry.offset<previous)throw Error('Overlapping ZIP entries');previous=entry.extentEnd;}
  return {path,entries};
 }finally{await file.close();}
}

async function consume(zip,entry,collect,max){
 if(!entry||entry.size>max)throw Error(`Entry missing or exceeds ${max} bytes`);
 let source=entry.compressed?createReadStream(zip.path,{start:entry.start,end:entry.start+entry.compressed-1}):null;
 if(source&&entry.method===8)source=source.pipe(createInflateRaw());
 let size=0,crc=0;const hash=createHash('sha256'),parts=[];
 if(source)for await(const part of source){size+=part.length;if(size>entry.size||size>max){source.destroy();throw Error('ZIP expands beyond declared limit');}crc=crc32(part,crc);hash.update(part);if(collect)parts.push(part);}
 if(size!==entry.size||crc!==entry.crc)throw Error(`ZIP size/CRC mismatch: ${entry.name}`);
 return collect?Buffer.concat(parts):hash.digest('hex');
}
export const entryBytes=(zip,name,max=256*1024*1024)=>consume(zip,zip.entries.get(name),true,max);
export const entryHash=(zip,name)=>consume(zip,zip.entries.get(name),false,0xfffffffe);

export async function writeZip(path,files){
 if(files.length>1024)throw Error('Too many pack files');
 await mkdir(dirname(path),{recursive:true});const output=await open(path,'wx'),central=[];let offset=0;
 try{
  const names=new Set();
  for(const {name,bytes} of files){
   if(!safePath(name)||names.has(name))throw Error('Invalid/duplicate output entry');names.add(name);
   const encoded=Buffer.from(name),compressed=deflateRawSync(bytes),crc=crc32(bytes);
   if(offset+compressed.length+encoded.length+30>=0xffffffff)throw Error('Pack too large');
   const local=Buffer.alloc(30);local.writeUInt32LE(0x04034b50,0);local.writeUInt16LE(20,4);local.writeUInt16LE(0x800,6);local.writeUInt16LE(8,8);local.writeUInt32LE(crc,14);local.writeUInt32LE(compressed.length,18);local.writeUInt32LE(bytes.length,22);local.writeUInt16LE(encoded.length,26);
   await writeAll(output,Buffer.concat([local,encoded,compressed]));
   const cd=Buffer.alloc(46);cd.writeUInt32LE(0x02014b50,0);cd.writeUInt16LE(20,4);cd.writeUInt16LE(20,6);cd.writeUInt16LE(0x800,8);cd.writeUInt16LE(8,10);cd.writeUInt32LE(crc,16);cd.writeUInt32LE(compressed.length,20);cd.writeUInt32LE(bytes.length,24);cd.writeUInt16LE(encoded.length,28);cd.writeUInt32LE(offset,42);central.push(cd,encoded);offset+=local.length+encoded.length+compressed.length;
  }
  const directory=Buffer.concat(central),end=Buffer.alloc(22);end.writeUInt32LE(0x06054b50,0);end.writeUInt16LE(files.length,8);end.writeUInt16LE(files.length,10);end.writeUInt32LE(directory.length,12);end.writeUInt32LE(offset,16);await writeAll(output,directory);await writeAll(output,end);await output.sync();
 }finally{await output.close();}
}

// Minimal read-only AXML decoder for package and version attributes.
export function apkIdentity(bytes){
 if(bytes.length<8||bytes.readUInt16LE(0)!==3||bytes.readUInt32LE(4)!==bytes.length)throw Error('Expected compiled Android manifest');
 let strings=null;
 const s=index=>index===0xffffffff?null:strings?.[index];
 for(let pos=bytes.readUInt16LE(2);pos+8<=bytes.length;){
  const type=bytes.readUInt16LE(pos),header=bytes.readUInt16LE(pos+2),size=bytes.readUInt32LE(pos+4);if(header<8||size<header||pos+size>bytes.length)throw Error('Invalid AXML chunk');
  if(type===1){
   if(header<28)throw Error('Invalid string pool');const count=bytes.readUInt32LE(pos+8),flags=bytes.readUInt32LE(pos+16),start=bytes.readUInt32LE(pos+20);if(count>100000||header+count*4>size)throw Error('Oversized string pool');strings=[];
   for(let n=0;n<count;n++){
    let at=pos+start+bytes.readUInt32LE(pos+header+n*4),length;
    const readLength=()=>{if(at>=pos+size)throw Error('Truncated string');let len=bytes[at++];if(len&128){if(at>=pos+size)throw Error('Truncated string');len=((len&127)<<8)|bytes[at++];}return len;};
    if(flags&256){readLength();length=readLength();if(at+length>=pos+size||bytes[at+length]!==0)throw Error('Invalid UTF8 string');strings.push(bytes.subarray(at,at+length).toString('utf8'));}
    else{if(at+2>pos+size)throw Error('Invalid UTF16 string');length=bytes.readUInt16LE(at);at+=2;if(length&0x8000){if(at+2>pos+size)throw Error('Invalid UTF16 string');length=((length&0x7fff)<<16)|bytes.readUInt16LE(at);at+=2;}if(at+length*2+2>pos+size||bytes.readUInt16LE(at+length*2)!==0)throw Error('Invalid UTF16 string');strings.push(bytes.subarray(at,at+length*2).toString('utf16le'));}
   }
  }else if(type===0x0102){
   if(!strings||header!==16||size<36)throw Error('Invalid manifest node');if(s(bytes.readUInt32LE(pos+20))!=='manifest'){pos+=size;continue;}
   const attrStart=bytes.readUInt16LE(pos+24),attrSize=bytes.readUInt16LE(pos+26),count=bytes.readUInt16LE(pos+28),values={};if(attrSize<20||16+attrStart+count*attrSize>size)throw Error('Invalid attributes');
   for(let n=0;n<count;n++){const a=pos+16+attrStart+n*attrSize,name=s(bytes.readUInt32LE(a+4)),raw=s(bytes.readUInt32LE(a+8)),type=bytes[a+15],data=bytes.readUInt32LE(a+16);if(['package','versionCode','versionCodeMajor','versionName'].includes(name)){if(Object.hasOwn(values,name))throw Error('Duplicate manifest identity');values[name]=raw??(type===3?s(data):([0x10,0x11].includes(type)?data:undefined));}}
   const code=Number(values.versionCode);if(!/^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$/.test(values.package||'')||!Number.isInteger(code)||code<1||Number(values.versionCodeMajor||0)!==0)throw Error('Unsupported package identity');return {packageName:values.package,versionCode:code,versionName:String(values.versionName||'')};
  }
  pos+=size;
 }
 throw Error('Manifest identity missing');
}
