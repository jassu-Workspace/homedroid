'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8');
const script = html.split('<script>')[1].split('</script>')[0];
test('module update calls the selected-phone API and recovers its button after failure', async () => {
  const start = script.indexOf('  async updateMod(b)');
  const method = script.slice(start, script.indexOf('\n  retry:', start));
  const calls = [], button = {dataset: {id: 'jellyfin'}, disabled: false};
  const context = vm.createContext({button, findMod: id => ({id, name: 'Jellyfin'}),
    api: async (path, options) => { calls.push({path, options}); throw new Error('Busy'); },
    run: async promise => { try { await promise; } catch {} },
  });
  await vm.runInContext(`const ACT = {${method}}; ACT.updateMod(button)`, context);
  assert.equal(calls[0].path, 'modules/jellyfin/update'); assert.equal(calls[0].options.method, 'POST');
  assert.equal(button.disabled, false);
});
test('SSH command and setup guides use the selected phone port', async () => {
  const elements = new Map();
  const element = s => { if (!elements.has(s)) elements.set(s, {textContent: ''}); return elements.get(s); };
  const context = vm.createContext({$: element, api: async p => p === 'ssh/history' ? {phone: []} : [], term: {histKind: 'phone'},
    sshPort: () => 2222, hostFor: () => 'den.local', setHTML() {}, icon() {}, esc: String, ext: (url, label) => label});
  const start = script.indexOf('async function renderSsh()');
  vm.runInContext(script.slice(start, script.indexOf("$('#keyForm').onsubmit", start)), context);
  await vm.runInContext('renderSsh()', context); assert.equal(element('#sshCmd').textContent, 'ssh -p 2222 den.local');
  const guides = script.slice(script.indexOf('const GUIDES ='), script.indexOf('/** The address this dashboard'));
  vm.runInContext(guides, context);
  const tunnel = vm.runInContext('GUIDES.tunnel.steps.at(-1).html()', context); // ext is needed by this step
  assert.match(tunnel, /port 2222/);
});
test('module cards render all five update states and header Update all controls', () => {
  const start = script.indexOf('// ---- Modules');
  const end = script.indexOf('const findMod =', start);
  assert.ok(start > 0 && end > start);
  const modSlice = script.slice(start, end);
  const ctx = vm.createContext({
    esc: s => String(s ?? '').replace(/[&<>"']/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c])),
    icon: name => `<i-${name}/>`,
    badge: st => `<badge>${st}</badge>`,
    appUrl: p => `http://host:${p}`,
    GUIDES: {},
    tailscaleInfo: () => '',
    setHTML() {},
    renderJob() {},
    $: () => ({}),
    api: async () => ({}),
    node: null,
  });
  vm.runInContext(modSlice + '\nthis.exports = {modUpdateBtn, renderModAppsActsMarkup, modCard, setModules: m => { modules = m; }};', ctx);
  const {modUpdateBtn, renderModAppsActsMarkup, modCard, setModules} = ctx.exports;
  const app = (id, name, update) => ({id, name, description: 'desc', port: 8000, kind: 'app', installed: true, enabled: true, state: 'running', update});

  const outBtn = modUpdateBtn(app('jellyfin', 'Jellyfin', {status: 'outdated', installedVersion: '10.10.6', availableVersion: '10.10.7'}), false);
  assert.match(outBtn, /class="btn primary sm"/);
  assert.doesNotMatch(outBtn, / disabled/);
  assert.match(outBtn, /10\.10\.6 → 10\.10\.7/);

  const curBtn = modUpdateBtn(app('qbittorrent', 'qBittorrent', {status: 'current', installedVersion: '5.1.0'}), false);
  assert.match(curBtn, /Up to date/);
  assert.match(curBtn, / disabled>/);

  const chkBtn = modUpdateBtn(app('adguard', 'AdGuard', {status: 'checking'}), false);
  assert.match(chkBtn, /Checking…/);
  assert.match(chkBtn, / disabled>/);

  const errApp = app('homeassistant', 'Home Assistant', {status: 'error', error: '<timeout>'});
  const errBtn = modUpdateBtn(errApp, false);
  assert.match(errBtn, /class="btn warn sm"/);
  assert.doesNotMatch(errBtn, / disabled/);
  setModules({job: {running: false}, core: [], apps: [errApp]});
  const errCard = modCard(errApp);
  assert.match(errCard, /Couldn't check for updates: &lt;timeout&gt;/);

  const unkBtn = modUpdateBtn(app('immich', 'Immich', {status: 'unknown'}), false);
  assert.match(unkBtn, /class="btn sm"/);
  assert.doesNotMatch(unkBtn, / disabled/);

  const actsOut = renderModAppsActsMarkup({
    job: {running: false},
    updateChecking: false,
    apps: [
      app('jellyfin', 'Jellyfin', {status: 'outdated'}),
      app('qbittorrent', 'qBittorrent', {status: 'current'}),
      app('adguard', 'AdGuard', {status: 'outdated'}),
      errApp,
    ],
  });
  assert.match(actsOut, /Update all \(2\)/);
  assert.match(actsOut, /data-act="updateAllMods" >/);

  const actsCur = renderModAppsActsMarkup({
    job: {running: false},
    updateChecking: false,
    apps: [app('qbittorrent', 'qBittorrent', {status: 'current'})],
  });
  assert.match(actsCur, /All up to date/);
  assert.match(actsCur, /data-act="updateAllMods" disabled>/);
});
test('renderModules triggers ?check=1 once per selected phone and retries after failure', async () => {
  const start = script.indexOf('// ---- Modules');
  const end = script.indexOf('const findMod =', start);
  const modSlice = script.slice(start, end);
  const calls = [];
  const elements = new Map();
  function element(id) {
    if (!elements.has(id)) elements.set(id, {value: '', classList: {toggle(_, hidden) { this.hidden = hidden; }}});
    return elements.get(id);
  }
  let failNext = true;
  const ctx = vm.createContext({
    esc: String,
    icon: n => `<i-${n}/>`,
    badge: String,
    appUrl: p => `http://host:${p}`,
    GUIDES: {},
    tailscaleInfo: () => '',
    setHTML(el, html) { el.html = html; },
    renderJob() {},
    $: element,
    node: null,
    api: async path => {
      calls.push(path);
      if (failNext) { failNext = false; throw new Error('Offline'); }
      return {core: [{name: "Zulu", id: "z"}, {name: "alpha", id: "a"}], apps: [{name: "Beta", id: "app-z"}], job: {running: false}, updateChecking: false};
    },
  });
  vm.runInContext(modSlice + '\nmodCard = x => x.name + "|"; this.exports = {drawModuleList, renderModules, setNodeVal: n => { node = n; }};', ctx);
  const {renderModules, setNodeVal} = ctx.exports;

  await assert.rejects(() => renderModules(), /Offline/);
  await renderModules();
  await renderModules();
  assert.equal(element('#modCore').html, 'alpha|Zulu|');
  assert.equal(element('#modApps').html, 'Beta|');
  element('#modSearch').value = ' Z ';
  ctx.exports.drawModuleList();
  assert.equal(element('#modCore').html, 'Zulu|');
  assert.equal(element('#modApps').html, 'Beta|');
  element('#modSearch').value = 'missing';
  setNodeVal('phone-2');
  await renderModules();
  await renderModules();

  assert.equal(element('#modCoreHeading').classList.hidden, true);
  assert.equal(element('#modAppsHeading').classList.hidden, true);
  assert.equal(element('#modNoMatches').classList.hidden, false);
  element('#modSearch').value = '';
  ctx.exports.drawModuleList();
  assert.equal(element('#modCore').html, 'alpha|Zulu|');
  assert.deepEqual(calls, ['modules?check=1', 'modules?check=1', 'modules', 'modules?check=1', 'modules']);
});
test('checkModUpdates and updateAllMods call expected APIs, prompt cleanly and recover button state', async () => {
  const start = script.indexOf('  async checkModUpdates(b)');
  const end = script.indexOf('\n  toggleMod,', start);
  assert.ok(start > 0 && end > start);
  const methods = script.slice(start, end);

  const calls = [], toasts = [], prompts = [];
  const apps = [
    {id: 'jellyfin', name: 'Jellyfin', installed: true, update: {status: 'outdated'}},
    {id: 'qbittorrent', name: 'qBittorrent', installed: true, update: {status: 'current'}},
    {id: 'adguard', name: 'AdGuard Home', installed: true, update: {status: 'outdated'}},
    {id: 'homeassistant', name: 'Home Assistant', installed: true, update: {status: 'error'}},
  ];
  let refreshed = 0, askResult = null, failNext = false;
  const ctx = vm.createContext({
    modules: {core: [], job: {running: false}, apps},
    $: () => ({}),
    setHTML() {},
    drawModuleList() {},
    toast: (msg, bad) => toasts.push({msg, bad: !!bad}),
    refresh: () => { refreshed++; },
    ask: async opts => { prompts.push(opts); return askResult; },
    run: async promise => { try { await promise; return true; } catch (e) { toasts.push({msg: e.message, bad: true}); return false; } },
    api: async (path, options) => {
      calls.push({path, options});
      if (failNext) { failNext = false; throw new Error('Busy'); }
      return {core: [], apps, job: {running: false}, updateChecking: false};
    },
  });
  vm.runInContext(`const ACT = {${methods}}; this.ACT = ACT;`, ctx);

  const chkBtn = {disabled: false};
  await ctx.ACT.checkModUpdates(chkBtn);
  assert.equal(calls[0].path, 'modules/check-updates');
  assert.equal(calls[0].options.method, 'POST');
  assert.equal(chkBtn.disabled, false);
  assert.equal(refreshed, 1);
  assert.equal(toasts[0].msg, 'Checked for updates');

  failNext = true;
  await ctx.ACT.checkModUpdates(chkBtn);
  assert.equal(chkBtn.disabled, false);
  assert.equal(refreshed, 2);
  assert.equal(toasts[1].bad, true);

  // Cancelled confirmation makes no API call.
  const allBtn = {disabled: false};
  askResult = null;
  await ctx.ACT.updateAllMods(allBtn);
  assert.equal(calls.length, 2);
  assert.match(prompts[0].text, /Jellyfin, AdGuard Home/);
  assert.doesNotMatch(prompts[0].text, /qBittorrent|Home Assistant/);

  // Confirmed sends only eligible outdated IDs and recovers button even on API error.
  askResult = {checks: []};
  failNext = true;
  await ctx.ACT.updateAllMods(allBtn);
  assert.equal(calls[2].path, 'modules/update-all');
  assert.equal(calls[2].options.method, 'POST');
  assert.deepEqual(JSON.parse(JSON.stringify(calls[2].options.body)), {ids: ['jellyfin', 'adguard']});
  assert.equal(allBtn.disabled, false);
});
test('deleting a library takes a typed word on top of the checkbox, for remove and clear', async () => {
  const start = script.indexOf('function libraryCheck(x)');
  const slice = script.slice(start, script.indexOf('async function toggleMod', start));
  assert.ok(start > 0);
  const media = {id: 'jellyfin', name: 'Jellyfin', storageLabel: 'Media library', storageDir: '/storage/emulated/0/Homedroid/Media', sharedWith: ['qBittorrent', 'Radarr']};
  const setup = answers => {
    const asked = [], calls = [], toasts = [];
    const ctx = vm.createContext({
      ask: async o => { asked.push(o); return answers.shift(); },
      api: (path, options) => { calls.push({path, body: options.body}); return Promise.resolve(); },
      run: async () => {}, toast: (m, bad) => toasts.push({m, bad}),
    });
    vm.runInContext(slice + '\nthis.exports = {removeMod, clearMod};', ctx);
    return {...ctx.exports, asked, calls, toasts};
  };

  // Library ticked, word typed: the second dialog names the folder and the other apps, and the word is sent.
  let s = setup([{checks: [false, true], value: ''}, {checks: [], value: 'DELETE'}]);
  await s.removeMod(media);
  assert.equal(s.asked.length, 2);
  assert.match(s.asked[1].text, /\/storage\/emulated\/0\/Homedroid\/Media/);
  assert.match(s.asked[1].text, /qBittorrent and Radarr use it too/);
  assert.equal(s.asked[1].input.placeholder, 'delete');
  assert.deepEqual(JSON.parse(JSON.stringify(s.calls)), [{path: 'modules/jellyfin/remove', body: {deleteData: true, deleteLibrary: true, confirmLibrary: 'DELETE'}}]);

  // Wrong word or cancel: nothing is sent.
  s = setup([{checks: [true, true], value: ''}, {checks: [], value: 'yes'}]);
  await s.removeMod(media);
  assert.equal(s.calls.length, 0); assert.equal(s.toasts[0].bad, true); assert.match(s.toasts[0].m, /Nothing was deleted/);
  s = setup([{checks: [true], value: ''}, null]);
  await s.clearMod(media);
  assert.equal(s.calls.length, 0);

  // Clear with the library and the word.
  s = setup([{checks: [true], value: ''}, {checks: [], value: 'delete'}]);
  await s.clearMod(media);
  assert.deepEqual(JSON.parse(JSON.stringify(s.calls)), [{path: 'modules/jellyfin/clear', body: {deleteLibrary: true, confirmLibrary: 'delete'}}]);

  // Without the library ticked there is no second step.
  s = setup([{checks: [true, false], value: ''}]);
  await s.removeMod(media);
  assert.equal(s.asked.length, 1);
  assert.deepEqual(JSON.parse(JSON.stringify(s.calls)), [{path: 'modules/jellyfin/remove', body: {deleteData: true, deleteLibrary: false}}]);
  s = setup([{checks: [false], value: ''}]);
  await s.clearMod(media);
  assert.deepEqual(JSON.parse(JSON.stringify(s.calls)), [{path: 'modules/jellyfin/clear', body: {deleteLibrary: false}}]);
});
test('Vaultwarden setup guide renders all steps and module card shows Setup guide button', () => {
  const guidesSlice = script.slice(script.indexOf('const GUIDES ='), script.indexOf('/** The address this dashboard'));
  const guideCtx = vm.createContext({
    lanIp: () => '192.168.1.20',
    tsDns: () => 'homedroid.tail1234.ts.net',
    sshPort: () => 8022,
    esc: s => String(s ?? ''),
    ext: (url, label) => `<a href="${url}">${label}</a>`,
  });
  vm.runInContext(guidesSlice + '\nthis.GUIDES = GUIDES;', guideCtx);
  const vwGuide = guideCtx.GUIDES.vaultwarden;
  assert.ok(vwGuide && vwGuide.steps.length === 6);
  const combined = vwGuide.steps.map(s => `${s.title}\n${s.html()}`).join('\n');
  assert.match(combined, /HTTPS/);
  assert.match(combined, /Cloudflare Tunnel/);
  assert.match(combined, /Cloudflare Access/);
  assert.match(combined, /Allow new signups/);
  assert.match(combined, /tailscale serve --bg --https=8443 http:\/\/127\.0\.0\.1:8000/);
  assert.match(combined, /Off.*Tailnet|serve reset.*funnel reset/);
  assert.match(combined, /caddy reverse-proxy --from https:\/\/127\.0\.0\.1:8443 --to http:\/\/127\.0\.0\.1:8000 --internal-certs --disable-redirects/);
  assert.match(combined, /ssh -L 8443:127\.0\.0\.1:8443/);
  assert.match(combined, /ws:\/\//);
  assert.match(combined, /cat \/var\/lib\/vaultwarden\/\.admin-token/);
  assert.match(combined, /homedroid\.tail1234\.ts\.net:8443/);
  assert.match(combined, /\/admin/);
  assert.match(combined, /Self-hosted/);

  const modSlice = script.slice(script.indexOf('// ---- Modules'), script.indexOf('const findMod ='));
  const modCtx = vm.createContext({
    esc: s => String(s ?? ''),
    icon: name => `<i-${name}/>`,
    badge: st => `<badge>${st}</badge>`,
    appUrl: p => `http://host:${p}`,
    GUIDES: guideCtx.GUIDES,
    tailscaleInfo: () => '',
    setHTML() {},
    renderJob() {},
    $: () => ({}),
    api: async () => ({}),
    node: null,
  });
  vm.runInContext(modSlice + '\nthis.exports = {modCard, setModules: m => { modules = m; }};', modCtx);
  const vwApp = {id: 'vaultwarden', name: 'Vaultwarden', description: 'desc', port: 8000, openable: false, kind: 'app', installed: true, enabled: true, state: 'running', update: {status: 'current'}};
  const jfApp = {id: 'jellyfin', name: 'Jellyfin', description: 'desc', port: 8096, openable: true, kind: 'app', installed: true, enabled: true, state: 'running', update: {status: 'current'}};
  modCtx.exports.setModules({job: {running: false}, core: [], apps: [vwApp, jfApp]});
  const card = modCtx.exports.modCard(vwApp);
  assert.match(card, /data-act="guide" data-id="vaultwarden"/);
  assert.match(card, /Setup guide/);
  assert.doesNotMatch(card, />.*Open</);
  assert.match(modCtx.exports.modCard(jfApp), />.*Open</);
});
function quotaContext(api) {
  const elements = new Map();
  const el = s => { if (!elements.has(s)) elements.set(s, {textContent: '', value: '', checked: false, disabled: false}); return elements.get(s); };
  const start = script.indexOf('// ---- CPU quota');
  assert.ok(start > 0, 'CPU quota section marker');
  const end = script.indexOf('// ---- ', start + 10);
  const context = vm.createContext({$: el, api});
  vm.runInContext(script.slice(start, end), context);
  return {context, el};
}
test('quota schedule text parses to windows and back, and rejects what the phone would reject', () => {
  const {context} = quotaContext(async () => ({}));
  const parse = t => vm.runInContext(`JSON.stringify(parseQuotaWindows(${JSON.stringify(t)}))`, context);
  assert.equal(parse('Mon-Fri 09:00-17:00'), '[{"days":[0,1,2,3,4],"start":"09:00","end":"17:00"}]');
  assert.equal(parse('Sat,Sun 22:00-06:00\n\n  Wed 9:30-24:00  '), '[{"days":[5,6],"start":"22:00","end":"06:00"},{"days":[2],"start":"09:30","end":"24:00"}]');
  assert.equal(parse('Fri-Mon 22:00-06:00'), '[{"days":[0,4,5,6],"start":"22:00","end":"06:00"}]', 'a range may wrap past Sunday');
  assert.equal(parse(''), '[]');
  for (const bad of ['Funday 09:00-17:00', 'Mon 9am-5pm', 'Mon', '09:00-17:00', 'Mon-Fri 09:00']) {
    assert.throws(() => vm.runInContext(`parseQuotaWindows(${JSON.stringify(bad)})`, context), /Use: Mon-Fri 09:00-17:00/, bad);
  }
  const back = vm.runInContext('quotaWindowsText([{days:[0,1,4],start:"22:00",end:"06:00"},{days:[5,6],start:"00:00",end:"24:00"}])', context);
  assert.equal(back, 'Mon,Tue,Fri 22:00-06:00\nSat,Sun 00:00-24:00');
});
test('quota status text names every mode', () => {
  const {context} = quotaContext(async () => ({}));
  const text = q => vm.runInContext(`quotaStatusText(${JSON.stringify(q)})`, context);
  assert.equal(text({mode: {name: 'run', reason: 'Quota is off'}, sharePercent: null}), 'Quota is off');
  assert.equal(text({mode: {name: 'nice', level: 19}, sharePercent: 33.4}), 'Lower priority (nice 19) · apps use 33% of the CPU');
  assert.equal(text({mode: {name: 'duty', runMs: 100, stopMs: 100}, sharePercent: 40}), 'Pausing briefly to hold the cap (runs 100 of 200 ms) · apps use 40% of the CPU');
  assert.equal(text({mode: {name: 'pause', reason: 'Battery 12%'}, sharePercent: 0}), 'Paused: Battery 12% · apps use 0% of the CPU');
});
test('quota form posts every field, shows the phone\'s error, and keeps what was typed', async () => {
  const calls = [];
  let reply = {ok: true};
  const {context, el} = quotaContext(async (path, opts) => {
    calls.push({path, opts});
    if (opts?.method === 'POST' && reply.error) throw new Error(reply.error);
    return {mode: {name: 'nice', level: 19}, sharePercent: 20, rules: {enabled: true, capPercent: 40, minBattery: 25, onlyCharging: true, maxTempC: 50, windows: []}, samples: []};
  });
  el('#quotaEnabled').checked = true; el('#quotaCap').value = '40'; el('#quotaMinBattery').value = '25';
  el('#quotaMaxTemp').value = '50'; el('#quotaOnlyCharging').checked = true; el('#quotaWindows').value = 'Mon-Fri 22:00-06:00';
  await vm.runInContext('saveQuota()', context);
  const post = calls.find(c => c.opts?.method === 'POST');
  assert.equal(post.path, 'quota');
  assert.deepEqual(JSON.parse(JSON.stringify(post.opts.body)), {enabled: true, capPercent: 40, minBattery: 25, onlyCharging: true, maxTempC: 50, windows: [{days: [0, 1, 2, 3, 4], start: '22:00', end: '06:00'}]});
  assert.equal(el('#quotaMessage').textContent, 'Quota saved'); assert.equal(el('#saveQuota').disabled, false);
  reply = {error: 'capPercent must be a whole number from 10 to 100'};
  el('#quotaCap').value = '5';
  await vm.runInContext('saveQuota()', context);
  assert.equal(el('#quotaMessage').textContent, 'capPercent must be a whole number from 10 to 100');
  assert.equal(el('#quotaCap').value, '5', 'the typed value stays');
  assert.equal(el('#saveQuota').disabled, false);
  el('#quotaWindows').value = 'nonsense';
  const before = calls.length;
  await vm.runInContext('saveQuota()', context);
  assert.match(el('#quotaMessage').textContent, /Use: Mon-Fri 09:00-17:00/); assert.equal(calls.length, before, 'nothing is sent for text that cannot be read');
});
