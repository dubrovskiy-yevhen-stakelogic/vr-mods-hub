'use strict';
(() => {
  const $ = id => document.getElementById(id);
  const native = typeof window.NativeHub !== 'undefined';
  const tr=(key,args={},fallback='')=>window.HubI18n?.text(key,args,fallback)||fallback;
  // GitHub limits API requests per network: say when the Hub may ask again instead of a bare "try later"
  const retryClock=()=>{const at=Number(state.githubRetryAt)||0;return at>Date.now()?new Date(at).toLocaleTimeString(window.HubI18n?.language||'en',{hour:'2-digit',minute:'2-digit'}):'';};
  const errText=(key,args,fallback)=>key==='core.error.rateLimit'&&retryClock()?tr('hub.rateLimitUntil',{time:retryClock()},`GitHub is limiting requests from your network for a while. Try again after ${retryClock()}.`):tr(key,args,fallback);
  const modMessage=m=>errText(m.messageKey,m.messageArgs||[],m.message||version(m));
  const esc = value => String(value ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
  const iconPaths = {
    grid:'<rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/>',
    download:'<path d="M12 3v12m-5-5 5 5 5-5M4 16v4h16v-4"/>',
    refresh:'<path d="M20 7v5h-5M4 17v-5h5"/><path d="M6 7a7 7 0 0 1 12-1l2 3M4 15l2 3a7 7 0 0 0 12-1"/>',
    bolt:'<path d="m13 2-9 12h7l-1 8 10-13h-7z"/>',
    settings:'<path d="m9 3-1 3-3 1-2 3 2 2v3l3 1 1 3h5l1-3 3-1 2-3-2-2V7l-3-1-1-3z"/><circle cx="11.5" cy="11" r="3"/>',
    headset:'<path d="M5 7c0-5 14-5 14 0M4 8h16l2 10-5 2-5-3-5 3-5-2z"/><path d="M7 11v4m5-5v4m5-3v4"/>',
    shield:'<path d="m12 3 8 3v6c0 5-8 9-8 9s-8-4-8-9V6z"/><path d="m8 12 3 3 5-6"/>',
    info:'<circle cx="12" cy="12" r="9"/><path d="M12 11v6m0-10v1"/>',
    leaf:'<path d="M20 3S7 2 4 9c-4 9 10 14 14 4 2-5 2-10 2-10ZM4 21 15 9"/>',
    bell:'<path d="M5 17h14l-2-4V9a5 5 0 0 0-10 0v4zm5 3h4M12 2v2"/>',
    play:'<path d="m8 4 12 8-12 8z"/>',
    arrow:'<path d="M5 12h14m-5-5 5 5-5 5"/>'
  };
  const icon = name => `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${iconPaths[name] || iconPaths.info}</svg>`;
  document.querySelectorAll('[data-icon]').forEach(el => el.innerHTML = icon(el.dataset.icon));

  const art = {
    'gta4-quest': {a:'#102630',b:'#43867e',label:'GTA IV',kicker:'LIBERTY CITY / VR',type:'city'},
    'vice-city': {a:'#422b62',b:'#c97392',label:'vice city',kicker:'VIRTUAL REALITY',type:'city'},
    'san-andreas': {a:'#57442b',b:'#c4a46a',label:'SAN ANDREAS',kicker:'GROVE STREET. HOME.',type:'city'},
    'harry-potter': {a:'#212b58',b:'#9b93b8',label:'Harry Potter',kicker:'STEP INTO THE MAGIC',type:'castle'},
    'gran-turismo-2': {a:'#193743',b:'#729fa9',label:'GRAN TURISMO 2',kicker:'THE REAL DRIVING SIMULATOR',type:'race'},
    'road-rash': {a:'#273e2e',b:'#a1ab66',label:'ROAD RASH',kicker:'JAILBREAK / VR',type:'road'},
    'rdr1': {a:'#652e2d',b:'#cb8362',label:'RED DEAD\nREDEMPTION',kicker:'THE FRONTIER IS YOURS',type:'desert'},
    'vigilante-8': {a:'#594432',b:'#b49166',label:'VIGILANTE 8',kicker:'2ND OFFENSE',type:'race'},
    'syphon-filter-2': {a:'#153b41',b:'#5b9694',label:'SYPHON FILTER 2',kicker:'TACTICAL ESPIONAGE / VR',type:'spy'}
  };
  function cover(id) {
    const a = art[id] || art['vice-city'];
    let forms = '';
    if (a.type === 'city') forms = '<circle cx="251" cy="55" r="36" fill="#f5d4b9" opacity=".38"/><path d="M0 106h25V58h26v48h12V35h31v71h13V67h20v39h18V46h24v60h20V73h21v33h28V70h22v36h40v54H0z" fill="#182329" opacity=".6"/><path d="m225 137 7-92m-2 20c-17-20-34-16-40-10 15-2 22 5 40 10m1-2c10-23 29-22 36-16-19-1-25 7-36 16m1-6c-4-19-15-25-22-23 10 9 16 14 22 23m0 8c20-9 29-3 33 7-17-9-22-9-33-7" stroke="#14282a" stroke-width="3" fill="#14282a"/><path d="M0 114h300M0 122h300" stroke="#eed0c8" opacity=".13"/>';
    if (a.type === 'castle') forms = '<circle cx="244" cy="36" r="23" fill="#e7dfce" opacity=".65"/><path d="m0 138 54-29 42 6 43-27 53 15 36-29 72 45v41H0z" fill="#1c2942"/><path d="M150 114V61h14V42h12v19h13v53h8V48l9-25 9 25v66h12V72l8-23 8 23v42h9V39l7-22 8 22v75h12v46H138v-46z" fill="#142239"/><path d="M157 72h3v6h-3zm17 13h3v6h-3zm30-24h3v6h-3zm30 25h3v6h-3zm24-31h3v6h-3z" fill="#e6c58a" opacity=".85"/><path d="m28 24 1 3m22 16 1 2m67-18 1 3m60-10 1 2m92 62 1 2" stroke="#ddd6ec" opacity=".6"/>';
    if (a.type === 'race') forms = '<path d="m173 70-92 90h219L207 70z" fill="#17272d" opacity=".8"/><path d="m190 78-8 82m29-82 62 82" stroke="#c9d4c7" stroke-width="2" stroke-dasharray="8 12" opacity=".45"/><path d="M0 70h300M0 75h300" stroke="#cadaaa" opacity=".22"/><path d="m150 103 16-29h57l19 29 5 28h-102z" fill="#afc9bd"/><path d="m172 80-10 21h67l-13-21z" fill="#2c4950"/><path d="M151 112h18m53 0h16" stroke="#f4ecc2" stroke-width="5"/><rect x="155" y="130" width="17" height="12" rx="3" fill="#162027"/><rect x="220" y="130" width="17" height="12" rx="3" fill="#162027"/><path d="M170 124h50" stroke="#253b3b" stroke-width="4"/>';
    if (a.type === 'road') forms = '<path d="m0 80 46-19 36 20 56-30 45 29 66-22 51 26v76H0z" fill="#213b2e" opacity=".65"/><path d="m173 66-97 94h224l-100-94z" fill="#26362f"/><path d="m190 75-8 85" stroke="#e4c889" stroke-width="3" stroke-dasharray="9 13"/><circle cx="209" cy="116" r="20" fill="none" stroke="#131f22" stroke-width="9"/><circle cx="269" cy="116" r="20" fill="none" stroke="#131f22" stroke-width="9"/><path d="m209 114 28-30 32 30h-60l18-4 9-35-16-8" fill="none" stroke="#bdcc9b" stroke-width="6"/><circle cx="235" cy="48" r="10" fill="#1c2929"/><path d="m234 60-13 16 20 13-7 19m-7-35 23 6 7 10" stroke="#1c2929" stroke-width="10" fill="none"/>';
    if (a.type === 'desert') forms = '<circle cx="241" cy="48" r="33" fill="#e5b589" opacity=".55"/><path d="m0 105 40-15 25-39h40l5 32 35 14 25-11 31-45h22l12 43 65 16v60H0z" fill="#753f36"/><path d="m0 130 90-17 65 8 60-14 85 21v32H0z" fill="#352f2c"/><path d="m225 126 2-38h12l6 38m-19-31-13 17m24-17 13 12" stroke="#242c29" stroke-width="6"/><circle cx="233" cy="77" r="7" fill="#242c29"/><path d="M219 73h27m-22-4h17" stroke="#242c29" stroke-width="5"/>';
    if (a.type === 'spy') forms = '<path d="M0 28h300M0 59h300M0 90h300M0 121h300M45 0v160M95 0v160M145 0v160M195 0v160M245 0v160" stroke="#aac9a5" opacity=".1"/><circle cx="230" cy="66" r="44" fill="none" stroke="#bed9b0" opacity=".25"/><circle cx="230" cy="66" r="30" fill="none" stroke="#bed9b0" opacity=".2"/><path d="M230 10v32m0 48v31m-56-55h32m49 0h31" stroke="#bed9b0" opacity=".4"/><circle cx="232" cy="61" r="12" fill="#192f33"/><path d="m221 76-14 42 14 42h15l-8-43 10-26 10 23 17-10-25-29z" fill="#192f33"/><path d="m238 80 36-10 3 7-30 15" fill="#172c30"/>';
    return `<svg viewBox="0 0 300 160" preserveAspectRatio="xMidYMid slice" xmlns="http://www.w3.org/2000/svg"><defs><linearGradient id="bg-${id}" x2="1" y2="1"><stop stop-color="${a.a}"/><stop offset="1" stop-color="${a.b}"/></linearGradient></defs><rect width="300" height="160" fill="url(#bg-${id})"/>${forms}</svg>`;
  }

  let state = {mods:[],busy:false,boost:{},preview:!native}, tab = 'library', filter = 'all', modalId = null, toastTimer, boostPending = false, gameConfirmFlow = null;
  const statusLabels = {
    unknown:['Проверить версию','neutral'], checking:['Проверяем…','neutral'], update:['Есть обновление','update'], current:['Актуальная версия','good'], ahead:['Новее релиза','good'], installed:['Обновлено','good'], available:['Доступно','neutral'], needs_base:['Нужны файлы игры','warn'], source_only:['Личная сборка','warn'], development:['В разработке','dev'], unavailable:['Скоро','dev'], downloading:['Загружаем…','update'], verifying:['Проверяем APK…','update'], ready:['Готово к установке','update'], confirmation:['Подтверди установку','update'], installing:['Устанавливаем…','update'], permission_required:['Нужно разрешение','warn'], signature_mismatch:['Другая подпись','warn'], error:['Нужна проверка','warn'], canceled:['Загрузка отменена','neutral']
  };
  const actionable = m => isGame(m)?!!(m.game&&(m.game.job||(m.game.offers||[]).some(f=>f!=='import-key'))):['update','ready','confirmation','permission_required'].includes(m.status)||m.personalAvailable&&m.installed&&!['older','same'].includes(m.personalComparison);
  const badge = m => isGame(m)&&m.game?gameBadge(m):baseBadge(m);
  const baseBadge = m => {const [label, cls] = m.status==='personal_available'?[tr('personal.authorUpdate'), 'update']:statusLabels[m.status] || statusLabels.unknown;return `<span class="badge ${cls}">${esc(label)}</span>`;};
  function button(action, id, text, cls='primary', symbol='') { return `<button class="button ${cls}" data-action="${esc(action)}" data-id="${esc(id)}" ${(state.busy||state.personalBusy) && !['launch','details','source','cancel','personal.cancel','confirm'].includes(action) ? 'disabled' : ''}>${symbol ? icon(symbol) : ''}${esc(text)}</button>`; }
  // An installed game whose version equals the release is played; its download stays in the details.
  const sameVersion = m => m.installed&&m.canLaunch&&m.status==='unknown';
  const offersDownload = m => m.canDownload&&!['current','ahead','installed'].includes(m.status)&&!sameVersion(m);
  function primaryAction(m) {
    if(m.personal?.active&&m.personal?.busy)return button('personal.cancel',m.id,tr('personal.cancel'),'secondary');
    if(isGame(m))return gamePrimary(m);
    if(m.canConfirm) return button('confirm',m.id,'Подтвердить');
    if(m.status === 'permission_required') return button('installPermission',m.id,'Разрешить установку');
    if(m.canInstall) return button('install',m.id,'Установить','primary','download');
    if(m.canResume) return button('download',m.id,tr('updates.resume',{},'Resume download'),'primary','download');
    if(m.personalAvailable&&m.personal?.hasKey&&actionable(m))return button('personal.download',m.id,tr('personal.download'),'primary','download');
    if(offersDownload(m)) return button('download',m.id,m.installed ? 'Обновить' : 'Скачать APK','primary','download');
    if(m.canLaunch) return button('launch',m.id,'Играть','secondary','play');
    return button('details',m.id,m.channel==='development'?'О проекте':'Подробнее','secondary');
  }
  function version(m) {
    if(m.personal?.active&&m.personal?.busy)return tr(m.personal.messageKey);
    if(m.modVersionKnown&&m.modRevision?.modVersion) return tr('personal.knownVersion',{version:m.modRevision.modVersion},`VR mod ${m.modRevision.modVersion}`);
    if(m.versionSource==='mod-metadata-required' && m.installed) return 'Версия VR-мода неизвестна';
    return m.installed ? `Установлено ${m.installedVersion || '—'}` : 'Не установлено';
  }

  // ---- RDR1 game build (docs/GAME-BUILD-PACK.md): card, detail panel, typed confirmation, Hub self-update banner ----
  const isGame=m=>m&&m.updatePolicy==='game-build';
  const gameClassText={STOCK:['rdr.class.stock','The original game is installed. Hub can build the VR mod for it on this headset.'],HUB_KEY:['rdr.class.hubKey','The VR mod is signed by a key this Hub holds. Updates install in place and your saves stay.'],FOREIGN_MOD:['rdr.class.foreign','The VR mod was installed with a key this Hub does not hold (for example from the PC kit).'],NETFLIX:['rdr.class.netflix','The Netflix edition is not supported. Use the Rockstar / Google Play edition.'],UNSUPPORTED:['rdr.class.unsupported','This installed RDR build is not supported by the Hub. Use the PC kit.'],NOT_INSTALLED:['rdr.class.notInstalled','Install Red Dead Redemption (Rockstar / Google Play edition) with all its extra packages first.']};
  const gameStepKey={CREATED:'rdr.step.preflight',PREFLIGHT_OK:'rdr.step.key',KEY_READY:'rdr.step.payload',PAYLOAD_OK:'rdr.step.build',SET_BUILT:'rdr.step.uninstall',SAVES_EXPORTED:'rdr.step.backup',SAVES_BACKED_UP:'rdr.step.pack',SAVES_PACKED:'rdr.step.uninstall',UNINSTALLED:'rdr.step.install',INSTALLED:'rdr.step.verify',VERIFIED:'rdr.step.restore',SAVES_RESTORED:'rdr.step.import',DONE:'rdr.done'};
  const gameStepFallback={'rdr.step.preflight':'Checking the installed game…','rdr.step.key':'Preparing the signing key…','rdr.step.payload':'Downloading the signed mod pack…','rdr.step.build':'Building the VR game files…','rdr.step.backup':'Backing up saves…','rdr.step.pack':'Adding your saves to the VR game files…','rdr.step.uninstall':'Removing the old game…','rdr.step.install':'Installing the VR game…','rdr.step.verify':'Verifying the installation…','rdr.step.restore':'Restoring saves…','rdr.step.import':'Waiting for the first game start…','rdr.done':'RDR1 VR is installed.'};
  const gameWaitFallback={USER_CONFIRM:'Confirm the system dialog to continue.',GAME_START_EXPORT:'Start RDR1, wait for the main menu and quit without loading a save, then select Continue.',GAME_START_IMPORT:'Start RDR1 once so it imports your saves, quit it, then select Continue.',GAME_FIRST_START:'Start Red Dead Redemption once and wait for its main menu (the first start shows the Rockstar screens), then quit without starting a new game or loading a save. Come back and select Continue.',GAME_FIRST_START_AGAIN:'The Hub still cannot find the game\'s data folder, so it cannot put your saves back yet. Your saves are safe: a copy is in Documents/VRModsHub/rdr1-saves. Quit Red Dead Redemption completely, restart the headset and turn on Wireless debugging. Then start the game once to its main menu, quit it and select Continue.',SHELL:'Connect local ADB here or on the Performance page, or choose the saves folder Documents/RDR1VR/saves. Then select Retry.',SAVES_FOLDER:'Start RDR1, wait for the main menu and quit without loading a save. Then select Continue, or choose the folder Documents/RDR1VR/saves again.',GAME_START_IMPORT_FOLDER:'Start RDR1 once and wait for its main menu. It imports your saves at that start. Quit, then select Continue.',SPACE:'Free up storage space, then select Retry.',RETRY:'The last step did not finish. Select Retry.'};
  const flowLabel={'first-install':['rdr.action.install','Install VR mod'],'key-update':['rdr.action.update','Update VR mod'],'import-key':['rdr.action.importKey','Import PC key'],'migrate':['rdr.action.migrate','Reinstall with saves'],'migrate-nosaves':['rdr.action.migrateNoSaves','Reinstall without saves']};
  function gameButton(action,id,key,fallback,cls='primary',symbol='',disabled=false){return `<button class="button ${cls}" data-action="${esc(action)}" data-id="${esc(id)}"${disabled?' disabled':''}>${symbol?icon(symbol):''}${esc(tr(key,{},fallback))}</button>`;}
  // Free space (GB as Quest Settings shows them) against what a setup flow needs; null when it fits or is unknown.
  const gb=(bytes,up)=>((up?Math.ceil:Math.floor)(Math.max(0,Number(bytes)||0)/1e8)/10).toLocaleString(window.HubI18n?.language||'en',{maximumFractionDigits:1});
  const spaceShort=(g,flow)=>{const free=Number(g?.freeBytes),need=Number(flow==='key-update'?g?.needUpdateBytes:g?.needBytes)||0;return Number.isFinite(free)&&free>=0&&need>0&&free<need?{need:gb(need,true),free:gb(free)}:null;};
  // the numbers of a failed space check, only while the space is still short (the probe re-measures it on every Hub start)
  const spaceFail=need=>{const free=Number(currentGame().freeBytes);return need>0&&Number.isFinite(free)&&free>=0&&free<need;};
  const spaceText=(key,need,fallback)=>{const free=gb(currentGame().freeBytes),n=gb(need,true);return tr(key,{need:n,free},fallback.replace('{need}',n).replace('{free}',free));};
  const gameSpaceLine=m=>{const g=m.game||{};if(g.job)return '';const s=(g.offers||[]).map(f=>spaceShort(g,f)).find(Boolean);return s?tr('rdr.spaceShort',s,'Not enough free space: this needs about {need} GB free, the headset has {free} GB. Free up space (for example, uninstall a game you do not play), then come back to the Hub.'.replace('{need}',s.need).replace('{free}',s.free)):'';};
  function gameJobText(job){
    if(!job)return '';
    if(job.errorCode==='game.storage'&&spaceFail(job.storageNeed))return spaceText('rdr.spaceRetry',job.storageNeed,'Not enough free space: about {need} GB is needed, the headset has {free} GB free. Free up space, then select Retry.');
    if(job.errorCode)return job.errorCode==='core.error.rateLimit'&&!retryClock()?tr('hub.rateLimitOver',{},'The GitHub limit is over. Select Retry to continue.'):errText(job.errorCode,{},job.errorCode);
    if(job.confirmOpened)return tr('rdr.confirmOpened',{},'The Quest install dialog is open. Confirm it once - after that the game installs by itself (up to a few minutes).');
    if(job.confirmLost)return tr('rdr.confirmLost',{},'The system dialog was closed. Select Retry to open it again.');
    if(job.waiting==='SHELL'&&!currentGame().docsSaves)return tr('rdr.source.connectWhy',{},'Your saves are inside the game, where only a debugging connection of this headset can read them. Press the button: the Hub shows every step.');
    if(job.waiting){const w=job.savesSource==='folder'&&job.waiting==='GAME_START_IMPORT'?'GAME_START_IMPORT_FOLDER':job.folderMissing?'GAME_FIRST_START_AGAIN':job.waiting;return tr('rdr.wait.'+w,{},gameWaitFallback[w]||'');}
    const key=gameStepKey[job.state]||'rdr.step.preflight';
    let text=tr(key,{},gameStepFallback[key]||'');
    if(job.running&&job.total>0)text+=' '+tr('rdr.progress',{done:Math.round(job.done/1048576),total:Math.round(job.total/1048576)},`${Math.round(job.done/1048576)} of ${Math.round(job.total/1048576)} MB`);
    return text;
  }
  function gameOfferButton(m,flow,cls){
    const [key,fallback]=flowLabel[flow];
    if(flow==='import-key')return gameButton('game.importKey',m.id,key,fallback,cls);
    const short=!!spaceShort(m.game,flow);
    if(flow==='key-update')return gameButton('game.start',m.id+'|key-update',key,fallback,cls,'download',short);
    return gameButton('game.typed',flow,key,fallback,cls,'download',short);
  }
  // Saves source (docs/GAME-BUILD-PACK.md section 14): local ADB, or the folder Documents/RDR1VR/saves the VR mod writes.
  const pairActions=[['boost.settings','performance.developerSettings','Developer settings'],['boost.pair','performance.pair','Pair with code'],['boost.wirelessConnect','performance.connectPort','Connect to port'],['boost.discover','performance.findPorts','Find ports']];
  const pairHelp=()=>tr('rdr.source.connectWhy',{},'Your saves are inside the game, where only a debugging connection of this headset can read them. Press the button: the Hub shows every step.');
  // one guided window (BoostUi SetupWizard): it checks each step itself, finds the ports, asks only for the six digits
  function pairButtons(){return `<button class="button primary" data-action="boost.wizard" data-id=""${boostPending?' disabled':''}>${esc(tr('performance.connectWizard',{},'Connect this headset (step by step)'))}</button>`;}
  function folderStatus(g){
    const f=g.savesFolder||{};
    if(f.valid)return tr('rdr.source.folderOk',{count:f.saves,time:new Date(f.written).toLocaleString(window.HubI18n?.language||'en')},'Saves folder: {count} saves, written {time}.');
    if(f.chosen)return tr('rdr.source.folderEmpty',{},'This folder has no save list from the VR mod. Start the game once with a VR mod that writes Documents/RDR1VR/saves, quit, and choose that folder again. Older VR mods need ADB.');
    return '';
  }
  function gameSourceHtml(g){
    if(g.shell)return `<p>${esc(tr('rdr.source.shellOk',{},'Local ADB is connected. Hub moves your saves and VR settings through it.'))}</p>`;
    const status=folderStatus(g);
    // the installed mod is older than the Documents saves folder (0.2.0, 0.3.0): the connection is the only source, no folder button
    if(!g.docsSaves&&!g.savesFolder?.valid)return `<p>${esc(pairHelp())}</p><div class="section-actions wrap-actions">${pairButtons()}</div>`;
    return `<p>${esc(tr('rdr.source.noShell',{},'Local ADB is not connected. Connect it here (recommended), or choose the saves folder Documents/RDR1VR/saves that the VR mod writes at every game start.'))}</p>`
      +`<div class="section-actions wrap-actions">${pairButtons()}</div><p class="muted">${esc(pairHelp())}</p>`
      +`<div class="modal-actions">${gameButton('game.pickSaves','','rdr.action.pickSaves','Choose saves folder','secondary')}</div>${status?`<p role="status">${esc(status)}</p>`:''}`;
  }
  const gameSourceReady=g=>!!(g.shell||g.savesFolder?.valid);
  function gameJobButtons(job,primaryOnly){
    if(!job)return '';
    const out=[];
    if(job.canConfirm)out.push(gameButton('game.confirm',job.runId,'rdr.action.confirm','Open system dialog'));
    if(job.canContinue)out.push(gameButton('game.continue',job.runId,'rdr.action.continue','Continue'));
    if(job.canRetry&&(job.waiting||job.errorCode))out.push(gameButton('game.retry',job.runId,'rdr.action.retry','Retry'));
    if(job.canPickSaves&&(currentGame().docsSaves||currentGame().savesFolder?.valid))out.push(gameButton('game.pickSaves','','rdr.action.pickSaves','Choose saves folder','secondary'));
    if(!primaryOnly&&job.pairInline&&['SHELL','SAVES_FOLDER'].includes(job.waiting))out.push(pairButtons());
    if(!primaryOnly&&job.canCancel&&!job.running)out.push(gameButton('game.cancel',job.runId,'rdr.action.cancel','Cancel setup','subtle'));
    if(!primaryOnly&&job.canCancel&&job.running)out.push(gameButton('game.cancel',job.runId,'rdr.action.cancel','Cancel setup','subtle'));
    if(!primaryOnly&&job.canStop)out.push(gameButton('game.typedStop',job.runId,'rdr.action.stop','Stop setup, keep files','subtle'));
    return primaryOnly?(out[0]||''):out.join('');
  }
  function gamePrimary(m){
    const g=m.game||{};
    if(g.job){const b=gameJobButtons(g.job,true);return b||button('details',m.id,tr(g.job.pastUninstall?'rdr.action.finish':'rdr.action.open',{},g.job.pastUninstall?'Finish RDR1 setup':'Setup in progress'),'secondary');}
    const offers=g.offers||[];
    if(offers.length)return gameOfferButton(m,offers[0],'primary');
    if(m.canLaunch)return button('launch',m.id,'Играть','secondary','play');
    return button('details',m.id,'Подробнее','secondary');
  }
  function gameBadge(m){
    const g=m.game||{};
    if(g.job)return `<span class="badge update">${esc(tr(g.job.pastUninstall?'rdr.badge.finish':'rdr.badge.running',{},g.job.pastUninstall?'Finish setup':'Setup running'))}</span>`;
    const map={STOCK:['rdr.badge.stock','Original game','neutral'],HUB_KEY:['rdr.badge.hubKey','VR mod · Hub key','good'],FOREIGN_MOD:['rdr.badge.foreign','VR mod · other key','warn'],NETFLIX:['rdr.badge.unsupported','Not supported','warn'],UNSUPPORTED:['rdr.badge.unsupported','Not supported','warn']};
    if((g.offers||[]).includes('key-update'))return `<span class="badge update">${esc(tr('personal.authorUpdate'))}</span>`;
    const row=map[g.class];
    return row?`<span class="badge ${row[2]}">${esc(tr(row[0],{},row[1]))}</span>`:baseBadge(m);
  }
  function gamePanel(m){
    const g=m.game||{},job=g.job,cls=g.class==='UNSUPPORTED'&&String(g.reason||'').startsWith('split set')?['rdr.class.missingParts','Red Dead Redemption on this headset is missing part of its game files: it was installed from a single .apk. Install the game again with all its extra packages, then come back to the Hub.']:gameClassText[g.class];
    const parts=[`<div class="personal-panel game-panel"><h3>${esc(tr('rdr.title',{},'RDR1 VR setup'))}</h3>`];
    if(cls)parts.push(`<p>${esc(tr(cls[0],{},cls[1]))}</p>`);
    if(g.releaseAvailable)parts.push(`<p>${esc(tr('rdr.release',{version:g.releaseVersion},'Signed VR build {version} is published.'.replace('{version}',g.releaseVersion)))}</p>`);
    else if(g.feedStatus==='not_published')parts.push(`<p>${esc(tr('personal.noRelease'))}</p>`);
    if(job){
      const steps=Math.max(1,job.stepCount||1),index=Math.max(0,job.stepIndex||0);
      parts.push(`<p role="status"><b>${esc(gameJobText(job))}</b></p><div class="card-progress"><span style="width:${Math.round(100*index/steps)}%"></span></div>`);
      if(job.pastUninstall)parts.push(`<p>${esc(tr('rdr.finishHelp',{path:job.setPath},'Your VR game files are kept in {path} until setup finishes.'.replace('{path}',job.setPath)))} ${esc(tr('rdr.keepAllApks',{},'Do not install a single .apk from that folder: the game works only with all of them installed together.'))}</p>`);
      if(job.pairInline&&['SHELL','SAVES_FOLDER'].includes(job.waiting))parts.push(`<p class="muted">${esc(pairHelp())}</p>`);
      if(job.canPickSaves&&folderStatus(g))parts.push(`<p role="status">${esc(folderStatus(g))}</p>`);
      if(job.docsDir)parts.push(`<p>${esc(tr('rdr.savesCopy',{dir:job.docsDir},'A copy of your saves is in Documents/VRModsHub/rdr1-saves/{dir}.'.replace('{dir}',job.docsDir)))}</p>`);
      parts.push(`<div class="modal-actions">${gameJobButtons(job,false)}</div>`);
    } else {
      const offers=g.offers||[];
      if(g.lastJob&&g.lastJob.errorCode==='game.stopped')parts.push(`<p>${esc(tr('rdr.stoppedKept',{path:g.lastJob.setPath||''},'Setup was stopped. The VR game files stay in {path} and your save copy in Documents/VRModsHub/rdr1-saves. From a PC, install all .apk files of that folder with adb install-multiple.'.replace('{path}',g.lastJob.setPath||'')))} ${esc(tr('rdr.keepAllApks',{},'Do not install a single .apk from that folder: the game works only with all of them installed together.'))}</p>`);
      else if(g.lastJob&&g.lastJob.state==='FAILED'&&g.lastJob.errorCode==='game.storage'&&spaceFail(g.lastJob.storageNeed))parts.push(`<p>${esc(spaceText('rdr.spaceStart',g.lastJob.storageNeed,'Not enough free space: about {need} GB is needed, the headset has {free} GB free. Free up space, then start again.'))} ${esc(tr('rdr.stopped',{},'RDR1 setup stopped. Your game was not changed.'))}</p>`);
      else if(g.lastJob&&(g.lastJob.state==='FAILED'||g.lastJob.state==='CANCELLED'))parts.push(`<p>${esc(tr(g.lastJob.errorCode||'rdr.stopped',{},g.lastJob.errorCode||''))} ${esc(tr('rdr.stopped',{},'RDR1 setup stopped. Your game was not changed.'))}</p>`);
      if(g.lastJob&&g.lastJob.state==='DONE')parts.push(`<p>${esc(tr('rdr.done',{},'RDR1 VR is installed.'))}</p>`);
      if(offers.includes('migrate'))parts.push(gameSourceHtml(g));
      if(g.hubKey&&g.hubKeyExport)parts.push(`<p>${esc(tr('rdr.keyExported',{path:g.hubKeyExport},'Your Hub key is saved to {path}. Keep a copy; the PC kit can use it with --keystore.'.replace('{path}',g.hubKeyExport)))}</p>`);
      const short=gameSpaceLine(m);
      if(short)parts.push(`<p class="space-short" role="status">${esc(short)}</p>`);
      if(offers.length)parts.push(`<div class="modal-actions">${offers.map((flow,i)=>gameOfferButton(m,flow,i===0?'primary':'secondary')).join('')}</div>`);
    }
    parts.push('</div>');
    return parts.join('');
  }
  function confirmGame(flow){
    const m=state.mods.find(m=>isGame(m)); if(!m) return;
    const g=m.game||{},waiver=flow==='migrate-nosaves',phrase=waiver?(g.waiverPhrase||'NO SAVES'):(g.confirmPhrase||'REINSTALL');
    const warn=flow==='first-install'?tr('rdr.firstInstallWarn',{gib:g.needGiB||18},`Hub builds the VR version from your installed game, uninstalls the original game and installs the VR build. Saves of the original game cannot be carried over. Rockstar's first-start screens appear again. This takes about 10-20 minutes and needs about ${g.needGiB||18} GB of free space.`)
      :waiver?tr('rdr.waiverWarn',{},'Your current saves will NOT be carried over, and no backup is made. Use this only when you do not need them.')
      :tr('rdr.migrateWarn',{gib:g.needGiB||18},`Hub builds the VR version, backs up your saves (when asked, start the game to the main menu and quit without loading a save), adds them to the VR game files, uninstalls the old build and installs the new one. The saves come through local ADB or from the folder Documents/RDR1VR/saves. Needs about ${g.needGiB||18} GB of free space.`);
    modalId=null; gameConfirmFlow=flow;
    $('modal-content').innerHTML=`<div class="eyebrow">${esc(tr('rdr.title',{},'RDR1 VR setup'))}</div><h2 id="modal-title">${esc(tr(flowLabel[flow][0],{},flowLabel[flow][1]))}</h2><p>${esc(warn)}</p>${flow==='migrate'?`<div id="game-source">${gameSourceHtml(g)}</div>`:''}<label class="typed-label" for="game-typed">${esc(tr('rdr.typeToConfirm',{phrase},`Type ${phrase} to confirm`))}</label><input id="game-typed" class="typed-input" autocomplete="off" autocapitalize="characters" spellcheck="false" maxlength="32" data-no-i18n><div class="modal-actions"><button class="button primary" id="game-typed-start" data-flow="${esc(flow)}" disabled>${esc(tr('rdr.start',{},'Start'))}</button>${button('close','',tr('common.cancel',{},'Cancel'),'secondary')}</div>`;
    showModal();
    const input=$('game-typed'),start=$('game-typed-start');
    const ready=()=>input.value.trim()===phrase;
    input.addEventListener('input',()=>{start.disabled=!ready();});
    start.addEventListener('click',()=>{if(!ready())return;const typed=input.value.trim();closeModal();dispatch('game.start',flow+'|'+typed);});
    input.focus();
  }
  const currentGame=()=>(state.mods.find(m=>isGame(m))||{}).game||{};
  /** Refreshes only the saves-source part of an open migrate confirmation (never the typed input). */
  function refreshGameConfirm(){
    if(!gameConfirmFlow||$('modal-overlay').hidden)return;
    const source=$('game-source'),input=$('game-typed'),start=$('game-typed-start'),g=currentGame();
    if(source)source.innerHTML=gameSourceHtml(g);
    if(input&&start){const phrase=gameConfirmFlow==='migrate-nosaves'?(g.waiverPhrase||'NO SAVES'):(g.confirmPhrase||'REINSTALL');start.disabled=input.value.trim()!==phrase;}
  }
  function confirmStop(runId){
    const m=state.mods.find(m=>isGame(m)); if(!m) return;
    const g=m.game||{},job=g.job||{},phrase=g.stopPhrase||'STOP',path=job.setPath||'';
    const warn=tr('rdr.stopWarn',{path},'Use this only when setup cannot finish. Hub stops the setup and keeps the VR game files in {path} and your save copies. Nothing is deleted; a PC can install the files with adb install-multiple.'.replace('{path}',path));
    modalId=null;
    $('modal-content').innerHTML=`<div class="eyebrow">${esc(tr('rdr.title',{},'RDR1 VR setup'))}</div><h2 id="modal-title">${esc(tr('rdr.action.stop',{},'Stop setup, keep files'))}</h2><p>${esc(warn)}</p><label class="typed-label" for="game-typed">${esc(tr('rdr.typeToConfirm',{phrase},`Type ${phrase} to confirm`))}</label><input id="game-typed" class="typed-input" autocomplete="off" autocapitalize="characters" spellcheck="false" maxlength="32" data-no-i18n><div class="modal-actions"><button class="button primary" id="game-typed-start" disabled>${esc(tr('rdr.action.stop',{},'Stop setup, keep files'))}</button>${button('close','',tr('common.cancel',{},'Cancel'),'secondary')}</div>`;
    showModal();
    const input=$('game-typed'),start=$('game-typed-start');
    input.addEventListener('input',()=>{start.disabled=input.value.trim()!==phrase;});
    start.addEventListener('click',()=>{if(input.value.trim()!==phrase)return;const typed=input.value.trim();closeModal();dispatch('game.stop',runId+'|'+typed);});
    input.focus();
  }
  // The Hub's own update check, under its version in the sidebar: so "no banner" is never a silent failure.
  function renderHubSelf(){
    const el=$('hub-self-status');if(!el)return;
    const h=state.hub,s=h?.status||'';
    const text=!h?'':s==='checking'?tr('hub.selfChecking',{},'Checking for a Hub update…')
      :s==='current'?tr('hub.selfCurrent',{},'The Hub is up to date')
      :(['update','ready','confirmation','permission_required','downloading','verifying','installing'].includes(s)||h.canInstall||h.canConfirm)?tr('hub.selfAvailable',{version:h.selfAssetVersion||h.latestVersion||''},'Hub update {version} is available'.replace('{version}',h.selfAssetVersion||h.latestVersion||''))
      :s==='error'?errText(h.messageKey,h.messageArgs||[],h.message||''):'';
    el.textContent=text;el.hidden=!text;el.classList.toggle('warn',s==='error');
  }
  function renderHubBanner(){
    // permission_required: the Hub may not install apps yet, so the banner offers the permission instead of an Install that cannot start
    const h=state.hub,html=!h||!(['update','ready','confirmation','permission_required','downloading','verifying','installing'].includes(h.status)||h.canInstall||h.canConfirm)?'':
      `<div class="hub-banner info-panel"><span>${icon('download')}</span><div><h3>${esc(tr('hub.updateTitle',{version:h.selfAssetVersion||h.latestVersion||''},'VR Mods Hub {version} is available'.replace('{version}',h.selfAssetVersion||h.latestVersion||'')))}</h3><p>${esc(modMessage(h))}</p>${h.status==='downloading'?`<div class="card-progress"><span style="width:${Math.max(0,Math.min(100,Number(h.progress)||0))}%"></span></div>`:''}</div><div class="wrap-actions">${h.canConfirm?button('confirm','hub',tr('hub.confirm',{},'Confirm update')):h.status==='permission_required'?button('installPermission','hub','Разрешить установку'):h.canInstall?button('install','hub',tr('hub.install',{},'Install Hub update'),'primary','download'):h.canDownload?button('hubDownload','hub',tr('hub.download',{},'Download Hub update'),'primary','download'):''}</div></div>`;
    for(const id of ['hub-banner-library','hub-banner-updates']){const el=$(id);if(el)el.innerHTML=html;}
  }
  function card(m) {
    const a = art[m.id] || art['vice-city'];
    const isDev=m.channel==='development';
    const progress=['downloading','verifying','installing'].includes(m.status)||m.personal?.active&&m.personal?.busy||isGame(m)&&m.game?.job?.running;
    if(isGame(m)&&m.game?.job?.running&&m.game.job.total>0)m={...m,progress:100*m.game.job.done/m.game.job.total};
    return `<article class="game-card"><button class="card-cover" data-action="details" data-id="${esc(m.id)}" aria-label="Подробнее: ${esc(m.title)}"><span class="cover-art">${cover(m.id)}</span><span class="cover-scrim"></span><span class="cover-tag ${isDev?'dev':''}">${isDev?'В РАЗРАБОТКЕ':'QUEST STANDALONE'}</span><span class="cover-label">${esc(a.label)}<small>${esc(a.kicker)}</small></span><span class="cover-arrow">↗</span></button><div class="card-info"><div class="card-title-row"><h3>${esc(m.title)}</h3>${m.installed?'<span class="installed-dot" title="Установлено на шлеме"></span>':''}</div><p class="game-category">${esc(m.subtitle || '')}</p><div class="version-row"><span class="version-text" title="${esc(version(m))}">${esc(version(m))}</span>${badge(m)}</div>${progress?`<div class="card-progress"><span style="width:${Math.min(100,Math.max(0,Number(m.progress)||0))}%"></span></div>`:''}${isGame(m)&&m.game?.job?`<p class="card-job">${esc(gameJobText(m.game.job))}</p>`:isGame(m)&&gameSpaceLine(m)?`<p class="card-job space-short">${esc(gameSpaceLine(m))}</p>`:''}<div class="card-buttons">${primaryAction(m)}<button class="button subtle details-button" data-action="details" data-id="${esc(m.id)}" aria-label="Информация об игре">${icon('info')}</button></div></div></article>`;
  }
  function render() {
    const mods=state.mods || [], count=mods.filter(actionable).length;
    $('device-name').textContent = state.device || 'Meta Quest';
    $('preview-banner').hidden = !state.preview;
    $('update-count').textContent=count; $('update-count').hidden=!count; $('filter-count').textContent=count;
    $('collection-count').textContent=mods.length;
    const installed=mods.filter(m=>m.installed).length;
    $('collection-subtitle').textContent=installed ? `${installed} на шлеме · Все твои миры в одном месте` : 'Все твои миры в одном месте';
    const filtered=mods.filter(m=>filter==='all'||filter==='installed'&&m.installed||filter==='update'&&actionable(m));
    $('games-grid').innerHTML=filtered.map(card).join(''); $('library-empty').hidden=filtered.length>0;
    const checked = state.lastChecked ? `Проверено ${formatTime(state.lastChecked)}` : 'Готов к проверке';
    $('last-check').textContent=state.busy?'Идёт проверка…':checked; $('updates-time').textContent=checked;
    ['check-button','updates-refresh','refresh-top'].forEach(id=>{$(id).disabled=!!(state.busy||state.personalBusy);$(id).classList.toggle('busy-spin',!!state.busy);});
    const personalActive=mods.find(m=>m.personal?.active&&m.personal?.busy);
    $('footer-status').textContent=personalActive?tr(personalActive.personal.messageKey):state.busy?'Выполняется задача…':errText(state.errorKey,state.errorArgs||[],state.error) || 'Готов к работе';
    renderHubBanner(); renderHubSelf(); renderUpdates(); renderBoost(); renderSettings();
    document.querySelectorAll('[data-app-version]').forEach(el=>{if(state.appVersion)el.textContent=state.appVersion;});
    if(modalId) renderDetail(modalId);
    refreshGameConfirm();
    window.HubI18n?.apply();
  }
  function formatTime(value) {
    const date=new Date(typeof value==='number'?value:value);
    if(Number.isNaN(date.getTime())) return String(value);
    return date.toLocaleTimeString(window.HubI18n?.language||'en',{hour:'2-digit',minute:'2-digit'});
  }
  function renderUpdates() {
    const mods=state.mods || [];
    const rows=mods.filter(m=>m.installed || actionable(m) || ['downloading','verifying','installing','error'].includes(m.status));
    $('updates-list').innerHTML=rows.length?rows.map(m=>`<article class="update-row"><div class="mini-cover" style="background:${art[m.id]?.a||'#263c39'};color:${esc(m.accent || '#c5f279')}">${esc(m.id==='gran-turismo-2'?'GT':m.title.slice(0,2).toUpperCase())}</div><div class="update-text"><h3>${esc(m.title)}</h3><p>${esc(isGame(m)&&m.game?.job?gameJobText(m.game.job):isGame(m)&&gameSpaceLine(m)||modMessage(m))}</p>${m.status==='downloading'?`<div class="card-progress"><span style="width:${Math.max(0,Math.min(100,Number(m.progress)||0))}%"></span></div>`:''}</div>${badge(m)}${primaryAction(m)}${m.id===state.activeId&&state.canCancel?button('cancel',m.id,'Отменить','subtle'):''}</article>`).join(''):'<div class="empty-state"><h3>Начнём с проверки</h3><p>Hub найдёт установленные моды и проверит официальные релизы.</p></div>';
  }
  function renderBoost() {
    const b=state.boost||{}; const connected=!!b.connected;
    $('boost-status').textContent=connected?'ЛОКАЛЬНОЕ ПОДКЛЮЧЕНИЕ АКТИВНО':'ТРЕБУЕТСЯ ДОСТУП ADB';
    $('boost-title').textContent=connected?'Управление шлемом подключено':'Подключи управление шлемом';
    const boostMessage=tr(b.messageCode,b.messageParams||{},b.message)||'Для изменения CPU и GPU требуется разрешённое локальное ADB-подключение.';
    const boostDetail=b.messageDetailCode?tr(b.messageDetailCode,b.messageDetailParams||{},''):'';
    $('boost-message').textContent=boostMessage+(boostDetail?' '+boostDetail:'');
    $('boost-connect').textContent=boostPending?'Подключение…':connected?'Проверить':'Подключить';
    $('boost-connect').disabled=boostPending;
    for(const kind of ['cpu','gpu']) {
      const value=b[`${kind}Level`];
      $(`${kind}-level`).textContent=!b.valuesVerified || value===undefined || value===null?'—':value===''?'Авто':String(value);
      if(!connected) $(`${kind}-level`).textContent='—';
      $(`${kind}-bars`).innerHTML=Array.from({length:7},(_,i)=>`<i class="${connected&&Number(value)>i?'filled':''}"></i>`).join('');
    }
    document.querySelectorAll('[data-profile]').forEach(el=>el.disabled=!connected||boostPending);
    $('boost-restore').disabled=!connected||!b.canRestore||boostPending;
    $('wireless-controls').querySelectorAll('button').forEach(el=>el.disabled=boostPending);
    $('game-profile-status').textContent=b.game?.running==='1'?tr('performance.activeGame',{profile:b.game.profile},`Game profile: ${b.game.profile}`):tr('performance.gameHelp');
    $('stop-game-profile').hidden=!(b.game?.running==='1'||b.game?.journal==='1');
    $('migrate-rdr-booster').hidden=b.game?.legacyRdr!=='1';
  }
  function renderSettings() {
    $('background-checks').textContent=tr(state.backgroundChecks===false?'settings.disabled':'settings.enabled',{},state.backgroundChecks===false?'Disabled':'Enabled');
    $('background-checks').setAttribute('aria-pressed',String(state.backgroundChecks!==false));
    $('install-permission').textContent=state.canRequestInstalls?'Разрешено':'Разрешить';
    $('install-permission').disabled=!!state.canRequestInstalls;
    $('install-permission-text').textContent=state.canRequestInstalls?'Готово. Каждую установку подтверждаешь в системном окне Quest.':'Разреши Hub устанавливать APK. Каждую установку подтверждаешь ты.';
    $('notifications').textContent=state.notificationsAllowed?'Разрешено':'Разрешить';
    $('notifications').disabled=!!state.notificationsAllowed;
  }
  function navigate(next) {
    if(!['library','updates','performance','settings'].includes(next)) return;
    tab=next; document.querySelectorAll('.page').forEach(el=>el.hidden=el.id!==`page-${tab}`);
    document.querySelectorAll('.nav-item').forEach(el=>el.classList.toggle('active',el.dataset.tab===tab));
    $('page-label').textContent={library:'Библиотека',updates:'Обновления',performance:'Производительность',settings:'Настройки'}[tab];
    closeModal(); window.scrollTo(0,0);
  }
  let previousFocus=null;
  function showModal() { if($('modal-overlay').hidden) previousFocus=document.activeElement; $('modal-overlay').hidden=false; window.HubI18n?.apply(); $('modal-close').focus(); }
  function closeModal() { $('modal-overlay').hidden=true; modalId=null; gameConfirmFlow=null; if(previousFocus && previousFocus.isConnected) previousFocus.focus(); previousFocus=null; }
  const verifiedCode=m=>m.candidateCode||(m.latestVersion===m.latestVerifiedTag&&m.assetDigest===m.latestVerifiedAssetDigest?m.latestVerifiedVersionCode:null);
  function renderDetail(id) {
    const m=state.mods.find(m=>m.id===id); if(!m) return;
    modalId=id;
    let available=m.candidateVersion || m.latestVersion || 'Не проверено';
    if(isGame(m)) available=m.game?.releaseAvailable?m.game.releaseVersion:m.personalFeedStatus==='not_published'?tr('personal.noRelease'):'—';
    if(m.updatePolicy==='source-only') available=m.channel==='development'?'В разработке':m.personalAvailable?m.personalReleaseVersion:m.personalFeedStatus==='not_published'?tr('personal.noRelease'):'Не проверено';
    let actions=primaryAction(m);
    if(m.canLaunch && (offersDownload(m)||m.canResume||m.canInstall||m.canConfirm)) actions+=button('launch',id,'Играть','secondary','play');
    if(sameVersion(m)&&m.canDownload&&!m.canInstall&&!m.canConfirm&&!m.canResume) actions+=button('download',id,'Скачать APK','secondary','download');
    if(m.repo) actions+=button('source',id,'Страница автора','subtle','arrow');
    // A details action inside its own dialog is unhelpful.
    if(actions.includes('data-action="details"')) actions=m.repo?button('source',id,'Страница автора','secondary','arrow'):'';
    if(m.canDiscard)actions+=button('discard',id,tr('updates.discard',{},'Remove downloaded update'),'subtle');
    const personal=m.personal||{},personalTools=isGame(m)?gamePanel(m):personal.eligible?`<div class="personal-panel"><h3>${esc(tr('personal.title'))}</h3><p>${esc(tr('personal.explanation'))}</p><p>${esc(tr(m.personalAvailable?'personal.releaseAvailable':m.personalFeedStatus==='not_published'?'personal.noRelease':'core.sourceOnly'))}</p><p>${esc(tr(personal.hasKey?'personal.keyReady':'personal.noKeyHelp'))}</p>${personal.active&&personal.messageKey?`<p role="status">${esc(tr(personal.messageKey))}</p>`:''}<div class="modal-actions">${button('personal.key',id,tr('personal.importKey'),'secondary')}${personal.hasKey?button('personal.pack',id,tr('personal.importPack'),'secondary'):''}${personal.hasKey&&m.personalAvailable?button('personal.download',id,tr('personal.download'),'primary','download'):''}${personal.busy&&personal.active?button('personal.cancel',id,tr('personal.cancel'),'subtle'):''}</div></div>`:'';
    const gameProfile=m.canLaunch&&(isGame(m)||m.id==='gta4-quest')?`<div class="game-profile-row"><span>${esc(tr('boost.rdrAlwaysBoost',{},'GPU boost: always on when started from the Hub'))}</span></div>`:m.canLaunch?`<div class="game-profile-row"><span>${esc(tr('performance.gameProfile'))}: ${esc(tr(({default:'boost.uiProfileDefault',balanced:'boost.uiProfileBalanced',high:'boost.uiProfileHigh',rdr:'boost.uiProfileRdr'}[m.gameProfile||'default']),{},m.gameProfile||'default'))}</span>${button('boost.gameProfile',id,tr('performance.gameProfile'),'secondary','bolt')}</div>`:'';
    const history=(m.history||[]).slice(-8).reverse().map(row=>`<li><time>${esc(new Date(row.at).toLocaleString(window.HubI18n?.language||'en'))}</time><span>${esc(tr(row.messageKey,row.messageArgs||[],row.status))}</span></li>`).join('');
    const description=m.updatePolicy==='source-only'&&m.channel!=='development'?tr('personal.about',{},m.description):m.description;
    $('modal-content').innerHTML=`<div class="eyebrow">${m.channel==='development'?'В РАЗРАБОТКЕ':'QUEST STANDALONE'}</div><h2 id="modal-title">${esc(m.title)}</h2>${badge(m)}<p>${esc(description)}</p><div class="modal-versions"><div><span>НА ШЛЕМЕ</span><strong>${esc(m.modVersionKnown?version(m):m.installed?(m.versionSource==='mod-metadata-required'?'VR-версия неизвестна':m.installedVersion):'Не установлено')}</strong>${m.installedCode?`<p>Сборка APK ${esc(m.installedCode)}</p>`:''}</div><div><span>В РЕЛИЗЕ</span><strong>${esc(m.candidateRevision?.modVersion||available)}</strong>${verifiedCode(m)?`<p>Сборка APK ${esc(verifiedCode(m))}</p>`:''}</div></div><p>${esc(modMessage(m))}</p>${m.dataRequirement?`<p>${esc(m.dataRequirement)}</p>`:''}${gameProfile}${personalTools}${m.releaseNotes?`<details><summary class="muted">Что нового в релизе</summary><div class="modal-notes">${esc(m.releaseNotes)}</div></details>`:''}<details class="history"><summary>${esc(tr('updates.history'))}</summary>${history?`<ol>${history}</ol>`:`<p>${esc(tr('updates.historyEmpty'))}</p>`}</details><div class="modal-actions">${actions}</div>`;
  }
  function detail(id) {renderDetail(id);showModal();}
  function download(id) {
    const m=state.mods.find(m=>m.id===id); if(!m) return;
    if(m.installed) {dispatch('download',id);closeModal();navigate('updates');return;}
    modalId=null;
    $('modal-content').innerHTML=`<div class="eyebrow">ПЕРВАЯ УСТАНОВКА</div><h2 id="modal-title">Сначала — файлы игры</h2><p>Hub установит приложение ${esc(m.title)}. Для запуска нужны оригинальные игровые данные, которые подготавливаются отдельно.</p><p>${esc(m.dataRequirement||'Файлы оригинальной игры не входят в APK.')}</p><div class="modal-actions">${button('downloadConfirmed',id,'Понятно, скачать APK')}${button('close','','Отмена','secondary')}</div>`;showModal();
  }
  function confirmBoost(profile) {
    modalId=null;
    $('modal-content').innerHTML=`<div class="eyebrow">ПРОФИЛЬ ДЛЯ ВСЕГО ШЛЕМА</div><h2 id="modal-title">${profile==='high'?'Больше производительности':'Сбалансированный профиль'}</h2><p>Будут запрошены CPU ${profile==='high'?'5':'4'} и GPU ${profile==='high'?'5':'3'}. Настройки действуют на все приложения, пока ты не восстановишь их или не перезагрузишь Quest.</p><p>Высокие уровни увеличивают расход батареи и нагрев. Если работает отдельный бустер RDR1, он может изменить эти значения.</p><div class="modal-actions">${button('applyProfile',profile,'Применить профиль')}${button('close','','Отмена','secondary')}</div>`;showModal();
  }
  function dispatch(action,id='') {
    if(!native) {toast('Это предпросмотр. Реальные действия доступны в APK на Quest.');return;}
    window.NativeHub.command(action,id);
  }
  function toast(text) {$('toast').textContent=text;$('toast').hidden=false;clearTimeout(toastTimer);toastTimer=setTimeout(()=>$('toast').hidden=true,6500);}
  document.addEventListener('click',e=>{
    const nav=e.target.closest('[data-tab]'); if(nav){e.preventDefault();navigate(nav.dataset.tab);return;}
    const f=e.target.closest('[data-filter]'); if(f){filter=f.dataset.filter;document.querySelectorAll('.filter').forEach(el=>el.classList.toggle('active',el===f));render();return;}
    const profile=e.target.closest('[data-profile]'); if(profile&&!profile.disabled){confirmBoost(profile.dataset.profile);return;}
    const control=e.target.closest('[data-action]'); if(!control||control.disabled)return;
    const action=control.dataset.action,id=control.dataset.id||'';
    if(action==='details'){detail(id);return;}
    if(action==='close'){closeModal();return;}
    if(action==='download'){download(id);return;}
    if(action==='downloadConfirmed'){closeModal();dispatch('download',id);navigate('updates');return;}
    if(action==='applyProfile'){closeModal();boostPending=native;renderBoost();dispatch('boostApply',id);return;}
    if(action==='game.typed'){confirmGame(id);return;}
    if(action==='game.typedStop'){confirmStop(id);return;}
    if(action==='hubDownload'){dispatch('download','hub');return;}
    if(action==='game.start'||action==='game.importKey'||action==='game.cancel'){closeModal();dispatch(action,id.startsWith('rdr1|')?id.slice(5):id);return;}
    dispatch(action,id);
  });
  ['check-button','updates-refresh','refresh-top'].forEach(id=>$(id).addEventListener('click',()=>dispatch('refresh')));
  $('modal-close').addEventListener('click',closeModal);
  $('modal-overlay').addEventListener('click',e=>{if(e.target===$('modal-overlay'))closeModal();});
  $('boost-connect').addEventListener('click',()=>{boostPending=native;renderBoost();dispatch(state.boost?.connected?'boostStatus':'boostConnect');});
  $('boost-restore').addEventListener('click',()=>{boostPending=native;renderBoost();dispatch('boostRestore');});
  $('open-system-settings')?.addEventListener('click',()=>dispatch('systemSettings'));
  $('install-permission').addEventListener('click',()=>dispatch('installPermission'));
  $('notifications').addEventListener('click',()=>dispatch('notifications'));
  $('background-checks').addEventListener('click',()=>{if(native)dispatch('backgroundChecks',String(state.backgroundChecks===false));else{state.backgroundChecks=state.backgroundChecks===false;render();}});
  window.addEventListener('hub-language',()=>render());
  document.addEventListener('keydown',e=>{
    if(e.key==='Escape'){closeModal();return;}
    if(e.key==='Tab'&&!$('modal-overlay').hidden){const nodes=[...$('modal-overlay').querySelectorAll('button:not(:disabled),summary,[tabindex="0"]')];const first=nodes[0],last=nodes[nodes.length-1];if(e.shiftKey&&document.activeElement===first){last.focus();e.preventDefault();}else if(!e.shiftKey&&document.activeElement===last){first.focus();e.preventDefault();}}
  });
  window.Hub={navigate,receive(next){if(!next||!Array.isArray(next.mods))return;state=next;boostPending=!!next.boostBusy;render();},toast,toastKey(key){toast(tr(key,{},key));},back(){if(!$('modal-overlay').hidden)closeModal();else if(tab!=='library')navigate('library');else toast('Закрыть окно можно через меню Quest.');}};
  if(native){try{window.Hub.receive(JSON.parse(window.NativeHub.getState()));}catch(e){toast('Не удалось прочитать каталог. Перезапусти Hub.');}}
  else {
    fetch('catalog.json').then(r=>r.json()).then(c=>{
      state={...state,mods:c.mods.map(m=>({...m,installed:['gran-turismo-2','harry-potter','road-rash','rdr1'].includes(m.id),installedVersion:m.id==='gran-turismo-2'?'0.8.21':m.id==='rdr1'?'1.58':m.id==='harry-potter'?'0.1.4.1':'0.1.0',installedCode:48,canLaunch:['gran-turismo-2','harry-potter','road-rash','rdr1'].includes(m.id),latestVersion:m.latestVerifiedTag,status:m.channel==='development'?'development':m.updatePolicy==='source-only'?'source_only':m.id==='gran-turismo-2'?'update':'current',canDownload:m.id==='gran-turismo-2'})),device:'Meta Quest 3',preview:true};render();
    }).catch(()=>{$('games-grid').innerHTML='<p class="muted">Для предпросмотра открой страницу через локальный HTTP-сервер. Приложение на Quest загружает каталог автоматически.</p>';});
    render();
  }
})();
