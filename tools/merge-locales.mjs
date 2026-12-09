import fs from 'node:fs';
const root='app/src/main/assets/';
const source=JSON.parse(fs.readFileSync(root+'i18n-source.json','utf8'));
const keys=Object.keys(source);
const languages=['en','uk','ru','de','es','fr','it','pl','pt','nl','cs','sv'];
const partial=process.argv.includes('--allow-partial');
const output={en:Object.fromEntries(Object.entries(source).map(([k,v])=>[k,v.en]))};
for(const file of ['locales-east.json','locales-west.json','locales-south.json','locales-north.json']){
  if(!fs.existsSync(root+file)){if(partial)continue;throw Error('Missing '+file);}
  Object.assign(output,JSON.parse(fs.readFileSync(root+file,'utf8')));
}
const slots=text=>[...text.matchAll(/\{([a-zA-Z0-9_]+)\}/g)].map(m=>m[1]).sort().join('|');
for(const language of languages){
  const dictionary=output[language];if(!dictionary){if(partial)continue;throw Error('Missing language '+language);}
  if(Object.keys(dictionary).length!==keys.length)throw Error('Wrong key count: '+language);
  for(const key of keys){
    if(typeof dictionary[key]!=='string'||!dictionary[key].trim())throw Error('Missing '+language+'/'+key);
    if(slots(dictionary[key])!==slots(output.en[key]))throw Error('Placeholder mismatch '+language+'/'+key);
  }
}
fs.writeFileSync(root+'locales.json',JSON.stringify(output)+'\n');
console.log(`Validated ${Object.keys(output).length} languages × ${keys.length} keys; wrote locales.json`);
