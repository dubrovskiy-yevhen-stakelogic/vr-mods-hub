// Executes the actual bundled shell functions with deterministic device-command
// substitutes. No headset, ADB, browser, /data or real property writes are used.
const fs = require('fs'), path = require('path'), cp = require('child_process'), assert = require('assert');
const root = path.resolve(__dirname, '../..');
const source = fs.readFileSync(path.join(root, 'app/src/main/assets/boost-watch.sh'), 'utf8');
const functions = source.slice(0, source.lastIndexOf('\ncase "$1" in'));
const bash = process.platform === 'win32' ? 'C:/Program Files/Git/bin/bash.exe' : '/bin/bash';
const unix = p => p.replaceAll('\\', '/').replace(/^([A-Z]):/i, (_, drive) => '/' + drive.toLowerCase());
let passed = 0;
function fixture(name, mode, profile = 'balanced', initialCpu = '', initialGpu = '') {
  const dir = path.join(root, 'work', 'boost-watcher-tests', name + '-' + Date.now());
  fs.mkdirSync(dir, {recursive:true});
  fs.writeFileSync(path.join(dir, 'cpu'), initialCpu); fs.writeFileSync(path.join(dir, 'gpu'), initialGpu);
  fs.writeFileSync(path.join(dir, 'tick'), '0');
  const actual = functions.replace('DIR=/data/local/tmp/vrmods-hub', `DIR='${unix(dir)}'`);
  const mocks = `
old_rdr_pid() { return 1; }
cat() { if [ "$1" = /proc/sys/kernel/random/boot_id ]; then echo 11111111-1111-1111-1111-111111111111; else command cat "$@"; fi; }
tick() { command cat "$DIR/tick"; }
date() { echo $((100000 + $(tick))); }
sleep() { t=$(($(tick)+1)); echo "$t" > "$DIR/tick"; if [ '${mode}' = external ] && [ "$t" = 3 ]; then printf 9 > "$DIR/cpu"; fi; }
getprop() { case "$1" in debug.oculus.cpuLevel) command cat "$DIR/cpu";; debug.oculus.gpuLevel) command cat "$DIR/gpu";; debug.rdrvr.boostd) command cat "$DIR/heartbeat" 2>/dev/null;; esac; }
setprop() { printf '%s|%s|%s\\n' "$(tick)" "$1" "$2" >> "$DIR/writes"; if [ '${mode}' = failure ] && [ "$1" = debug.oculus.gpuLevel ] && [ "$2" = 3 ]; then return 1; fi; case "$1" in debug.oculus.cpuLevel) printf '%s' "$2" > "$DIR/cpu";; debug.oculus.gpuLevel) printf '%s' "$2" > "$DIR/gpu";; debug.rdrvr.boostd) printf '%s' "$2" > "$DIR/heartbeat";; esac; }
pidof() { [ '${mode}' != timeout ] && [ "$(tick)" -ge 1 ] && [ "$(tick)" -lt 6 ]; }
head() { case "$3" in /sdcard/Android/data/*/files/rdrvr/boost.req) case "$(tick)" in 1) echo 6;; 3) echo 0;; *) echo 7;; esac;; *) command head "$@";; esac; }
dumpsys() {
  [ "$1" = -t ] && shift 2
  if [ "$1" = thermalservice ]; then if [ '${mode}' = thermal ] && [ "$(tick)" = 3 ]; then echo 'Thermal Status: 2'; else echo 'Thermal Status: 0'; fi
  elif [ "$1" = power ]; then if [ '${mode}' = asleep ] && [ "$(tick)" = 3 ]; then echo 'mWakefulness=Asleep'; else echo 'mWakefulness=Awake'; fi
  elif [ '${mode}' != pause ] || [ "$(tick)" != 3 ]; then echo 'ResumedActivity: ActivityRecord{x u0 com.miamivr.quest/.MainActivity t3}'; fi
}
run run '${profile === 'rdr' ? 'com.rockstargames.rdr' : 'com.miamivr.quest'}' '${profile}'
`;
  const harness = path.join(dir, 'harness.sh'); fs.writeFileSync(harness, actual + mocks);
  const result = cp.spawnSync(bash, [unix(harness)], {encoding:'utf8',timeout:15000});
  assert.equal(result.status, 0, name + ': ' + result.stderr + result.stdout);
  const read = f => fs.existsSync(path.join(dir,f)) ? fs.readFileSync(path.join(dir,f), 'utf8') : '';
  return {cpu:read('cpu'),gpu:read('gpu'),state:read('state'),writes:read('writes'),journal:fs.existsSync(path.join(dir,'journal'))};
}
let r = fixture('normal-exit','normal');
assert.equal(r.cpu,''); assert.equal(r.gpu,''); assert.match(r.writes,/cpuLevel\|4/); assert.match(r.writes,/gpuLevel\|3/); assert.match(r.state,/state=exited/); assert.equal(r.journal,false); passed++;
r=fixture('pause-resume','pause');
assert.match(r.writes,/3\|debug.oculus.cpuLevel\|\n/); assert.match(r.writes,/4\|debug.oculus.cpuLevel\|4/); assert.equal(r.cpu,''); passed++;
r=fixture('thermal-pause','thermal');
assert.match(r.writes,/3\|debug.oculus.gpuLevel\|\n/); assert.match(r.writes,/4\|debug.oculus.gpuLevel\|3/); passed++;
r=fixture('preserve-other-tool','external');
assert.equal(r.cpu,'9'); assert.equal(r.gpu,''); assert.match(r.state,/state=external_change/); passed++;
r=fixture('launch-timeout','timeout');
assert.equal(r.writes,''); assert.match(r.state,/state=launch_timeout/); assert.equal(r.journal,false); passed++;
r=fixture('restore-nonempty-baseline','normal','high','2','1');
assert.equal(r.cpu,'2'); assert.equal(r.gpu,'1'); assert.match(r.writes,/gpuLevel\|5/); passed++;
r=fixture('partial-write-rollback','failure');
assert.equal(r.cpu,''); assert.equal(r.gpu,''); assert.match(r.state,/state=apply_failed/); assert.equal(r.journal,false); passed++;
r=fixture('rdr-request-compatibility','normal','rdr','2','1');
assert.match(r.writes,/1\|debug.oculus.gpuLevel\|6/); assert.match(r.writes,/2\|debug.oculus.cpuLevel\|8/); assert.match(r.writes,/2\|debug.oculus.gpuLevel\|7/); assert.match(r.writes,/3\|debug.oculus.gpuLevel\|1/); assert.equal(r.cpu,'2'); assert.equal(r.gpu,'1'); assert.equal(r.journal,false); passed++;
r=fixture('headset-sleep-resume','asleep');
assert.match(r.writes,/3\|debug.oculus.cpuLevel\|\n/); assert.match(r.writes,/4\|debug.oculus.cpuLevel\|4/); assert.equal(r.cpu,''); assert.equal(r.gpu,''); passed++;
console.log(`${passed} shell watcher lifecycle scenarios passed`);
