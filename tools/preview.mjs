import http from 'node:http';
import {readFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';
const root=new URL('../app/src/main/assets/',import.meta.url);
const types={'index.html':'text/html; charset=utf-8','hub.css':'text/css; charset=utf-8','hub.js':'text/javascript; charset=utf-8','i18n.js':'text/javascript; charset=utf-8','locales.json':'application/json; charset=utf-8','i18n-source.json':'application/json; charset=utf-8','catalog.json':'application/json; charset=utf-8'};
const server=http.createServer(async(req,res)=>{
  const name=new URL(req.url,'http://localhost').pathname.slice(1)||'index.html';
  if(!Object.hasOwn(types,name)){res.writeHead(404);res.end();return;}
  try{res.writeHead(200,{'Content-Type':types[name],'Cache-Control':'no-store'});res.end(await readFile(new URL(name,root)));}
  catch{res.writeHead(500);res.end('Cannot read preview asset');}
});
server.listen(8765,'127.0.0.1',()=>process.stdout.write('Preview: http://127.0.0.1:8765\n'));
