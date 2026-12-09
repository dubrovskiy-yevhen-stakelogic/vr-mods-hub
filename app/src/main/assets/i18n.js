'use strict';
(() => {
  const languages={en:'English',uk:'Українська',ru:'Русский',de:'Deutsch',es:'Español',fr:'Français',it:'Italiano',pl:'Polski',pt:'Português',nl:'Nederlands',cs:'Čeština',sv:'Svenska'};
  let locale='en', dictionaries={}, source={}, lookup=new Map(), patterns=[], ready=false;
  const records=new WeakMap(), attrRecords=new WeakMap();
  function format(value,args={}) {return String(value).replace(/\{([a-zA-Z0-9_]+)\}/g,(m,key)=>args[key]===undefined?m:String(args[key]));}
  function text(key,args={},fallback='') {return format(dictionaries[locale]?.[key] ?? dictionaries.en?.[key] ?? fallback ?? key,args);}
  function translated(value) {
    const trim=value.trim(); if(!trim)return value;
    let result; const key=lookup.get(trim);
    if(key) result=text(key,{},trim);
    else for(const p of patterns){const m=p.regex.exec(trim);if(m){const args={};p.names.forEach((n,i)=>args[n]=m[i+1]);result=text(p.key,args,trim);break;}}
    return result===undefined?value:value.slice(0,value.indexOf(trim))+result+value.slice(value.indexOf(trim)+trim.length);
  }
  function apply(root=document.body) {
    if(!ready||!root)return;
    const walker=document.createTreeWalker(root,NodeFilter.SHOW_TEXT);
    let node;
    while((node=walker.nextNode())) {
      if(node.parentElement?.closest('script,style,.modal-notes,[data-no-i18n]'))continue;
      const prev=records.get(node);const original=prev&&prev.output===node.nodeValue?prev.original:node.nodeValue;
      const output=translated(original);records.set(node,{original,output});if(node.nodeValue!==output)node.nodeValue=output;
    }
    root.querySelectorAll('[title],[aria-label],[data-i18n]').forEach(el=>{
      if(el.closest('[data-no-i18n]'))return;
      if(el.dataset.i18n){const output=text(el.dataset.i18n,{},el.textContent);if(el.textContent!==output)el.textContent=output;}
      let previous=attrRecords.get(el)||{};
      for(const attr of ['title','aria-label']){if(!el.hasAttribute(attr))continue;const current=el.getAttribute(attr);const record=previous[attr];const original=record&&record.output===current?record.original:current;const output=translated(original);previous[attr]={original,output};if(current!==output)el.setAttribute(attr,output);}
      attrRecords.set(el,previous);
    });
    const picker=document.getElementById('language-picker');if(picker&&picker.value!==locale)picker.value=locale;
  }
  function setLanguage(value,persist=false) {
    locale=Object.hasOwn(languages,value)?value:'en';
    document.documentElement.lang=locale;
    if(persist){if(window.NativeHub)window.NativeHub.command('language',locale);else try{localStorage.setItem('vrmods.language',locale);}catch{}}
    apply();
    window.dispatchEvent(new CustomEvent('hub-language',{detail:locale}));
  }
  const escapeRegex=s=>s.replace(/[.*+?^${}()|[\]\\]/g,'\\$&');
  const promise=Promise.all([fetch('locales.json').then(r=>{if(!r.ok)throw Error('locales');return r.json();}),fetch('i18n-source.json').then(r=>{if(!r.ok)throw Error('source');return r.json();})]).then(([all,keys])=>{
    dictionaries=all;source=keys;
    for(const[key,row]of Object.entries(source)) {
      for(const value of [row.ru,row.en]) {
        if(!value)continue;
        if(/\{[a-zA-Z0-9_]+\}/.test(value)){
          const names=[];let last=0,regex='^';
          for(const match of value.matchAll(/\{([a-zA-Z0-9_]+)\}/g)){regex+=escapeRegex(value.slice(last,match.index))+'(.+?)';names.push(match[1]);last=match.index+match[0].length;}
          regex+=escapeRegex(value.slice(last))+'$';patterns.push({key,names,regex:new RegExp(regex)});
        } else lookup.set(value,key);
      }
    }
    try{locale=window.NativeHub?JSON.parse(window.NativeHub.getState()).language||'en':localStorage.getItem('vrmods.language')||'en';}catch{locale='en';}
    ready=true;
    const picker=document.getElementById('language-picker');
    if(picker){for(const[code,label]of Object.entries(languages)){const option=document.createElement('option');option.value=code;option.textContent=label;picker.append(option);}picker.addEventListener('change',()=>setLanguage(picker.value,true));}
    setLanguage(locale);
    let scheduled=false;new MutationObserver(()=>{if(scheduled)return;scheduled=true;queueMicrotask(()=>{scheduled=false;apply();});}).observe(document.body,{childList:true,subtree:true,characterData:true,attributes:true,attributeFilter:['aria-label','title']});
  }).catch(error=>{document.documentElement.lang='en';console.error('Could not load translations',error);}).finally(()=>document.documentElement.classList.remove('i18n-loading'));
  window.HubI18n={ready:promise,text,apply,setLanguage,get language(){return locale;},languages};
})();
