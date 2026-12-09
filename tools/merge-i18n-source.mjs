import fs from 'node:fs';
const path='app/src/main/assets/i18n-source.json';
const data=JSON.parse(fs.readFileSync(path,'utf8'));
const code=fs.readFileSync('app/src/main/java/org/vrmods/hub/core/CoreMessages.java','utf8');
for(const match of code.matchAll(/ENGLISH\.put\("([^"]+)", "((?:[^"\\]|\\.)*)"\);/g)){
  const key=match[1],en=JSON.parse('"'+match[2]+'"');data[key]={ru:data[key]?.ru||'',en};
}
const boost=JSON.parse(fs.readFileSync('docs/boost-message-keys.json','utf8'));
for(const [key,en] of Object.entries(boost))data[key]={ru:data[key]?.ru||'',en};
const notifications={'notification.channel':'Mod updates','notification.channelDescription':'APK downloads and installation confirmation','notification.title':'Mod update','notification.preparing':'Preparing the file…','notification.downloading':'Downloading a mod','notification.progress':'Downloaded','notification.confirmTitle':'Confirm the mod installation','notification.confirmBody':'Open the Quest system installer'};
for(const[key,en]of Object.entries(notifications))data[key]={ru:data[key]?.ru||'',en};
fs.writeFileSync(path,JSON.stringify(data,null,2)+'\n');console.log(Object.keys(data).length+' total keys');

