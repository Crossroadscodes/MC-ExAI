const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const html = fs.readFileSync(path.join(__dirname, '../../main/resources/web/admin.html'), 'utf8');
const script = html.match(/<script>([\s\S]*?)<\/script>/)[1];
new vm.Script(script);
const functions = script.slice(script.indexOf('  async function cliLoadSessions()'), script.indexOf('  async function cliRefreshAfterCommand('));

function element(tag) {
  const item = { tag, children: [], disabled: false, value: 'draft', className: '', attributes: {} };
  item.append = (...children) => item.children.push(...children);
  item.appendChild = child => item.children.push(child);
  item.setAttribute = (name, value) => { item.attributes[name] = value; };
  Object.defineProperty(item, 'innerHTML', { set(value) { item.children = []; item.html = value; }, get() { return item.html; } });
  return item;
}

function fixture(handler, confirm = true, originalTranscript = false) {
  const elements = Object.fromEntries(['cliSessions', 'cliInput', 'cliContinue', 'cliOut'].map(id => [id, element('div')]));
  const newButton = element('button'); newButton.className = 'cli-new-session';
  const calls = { requests: [], alerts: [], transcripts: [], storage: {} };
  const buttons = () => {
    const result = [newButton];
    function visit(item) {
      if (item.tag === 'button') result.push(item);
      item.children.forEach(visit);
    }
    elements.cliSessions.children.forEach(visit);
    return result;
  };
  const context = vm.createContext({
    document: { getElementById: id => elements[id], createElement: element, querySelectorAll: buttons },
    window: { confirm: () => confirm, alert: message => calls.alerts.push(message) },
    localStorage: { setItem: (key, value) => { calls.storage[key] = value; } },
    fetch: async (url, options) => { calls.requests.push({ url, options }); return handler(url, options); },
    calls
  });
  vm.runInContext(`
    let LANG = 'en_US';
    let cliRequestBusy = false, cliDeleteBusy = false, cliSessionsLoadId = 0;
    let cliAiSessionId = 'active', cliPendingConfirmIds = ['pending'], cliHist = ['old'], cliHistIdx = 0;
    let cliCurrentMd = null, cliLiveStatus = null, cliAutoFollowOutput = false;
    function makeId() { return 'fresh'; }
    function cliAutoResize() {}
    function cliFormatTime() { return 'time'; }
    function cliApplyMeta(data) { if (data.aiSessionId) cliAiSessionId = data.aiSessionId; }
    ${functions}
    ${originalTranscript ? '' : 'cliLoadTranscript = async function() { calls.transcripts.push(cliAiSessionId); };'}
    globalThis.api = {
      remove: cliDeleteSession, list: cliLoadSessions, transcript: cliLoadTranscript,
      switchSession: cliSwitchSession, newSession: cliNewSession,
      setSession(id) { cliAiSessionId = id; },
      setBusy(value) { cliRequestBusy = value; cliSetSessionControls(); },
      state() { return { id:cliAiSessionId, deleting:cliDeleteBusy, pending:cliPendingConfirmIds.slice(), history:cliHist.slice() }; }
    };
  `, context);
  return { api: context.api, calls, elements, buttons };
}

function response(status, data) { return { status, ok: status >= 200 && status < 300, json: async () => data }; }

test('cancelled confirmation does not issue requests or change the active session', async () => {
  const state = fixture(() => { throw new Error('Unexpected fetch'); }, false);
  await state.api.remove('active', 'Example');
  assert.equal(state.calls.requests.length, 0);
  assert.equal(state.api.state().id, 'active');
});

test('deleting the active session creates a clean session and refreshes the sidebar', async () => {
  const state = fixture(url => url.endsWith('/delete') ? response(200, { ok:true }) : response(200, { sessions:[] }));
  await state.api.remove('active', 'Example');
  assert.equal(state.api.state().id, 'fresh');
  assert.equal(state.api.state().pending.length, 0);
  assert.equal(state.api.state().history.length, 0);
  assert.equal(state.calls.storage['exai.cli.aiSessionId'], 'fresh');
  assert.deepEqual(state.calls.transcripts, ['fresh']);
  assert.equal(state.elements.cliInput.value, '');
  assert.equal(state.elements.cliInput.disabled, false);
  assert.equal(JSON.parse(state.calls.requests[0].options.body).id, 'active');
});

test('deleting another session preserves the current draft, progress and history', async () => {
  const state = fixture(url => url.endsWith('/delete') ? response(200, { ok:true }) : response(200, { sessions:[] }));
  await state.api.remove('other', 'Other');
  assert.equal(state.api.state().id, 'active');
  assert.equal(state.api.state().pending.length, 1);
  assert.equal(state.api.state().history.length, 1);
  assert.equal(state.elements.cliInput.value, 'draft');
  assert.equal(state.calls.transcripts.length, 0);
});

test('a conversation already removed elsewhere is treated as deleted', async () => {
  const state = fixture(url => url.endsWith('/delete') ? response(404, { ok:false }) : response(200, { sessions:[] }));
  await state.api.remove('active', 'Example');
  assert.equal(state.api.state().id, 'fresh');
  assert.equal(state.calls.alerts.length, 0);
});

test('busy and storage failures retain the current conversation and show an error', async () => {
  for (const status of [409, 500]) {
    const state = fixture(() => response(status, { ok:false, error:'retry later' }));
    await state.api.remove('active', 'Example');
    assert.equal(state.api.state().id, 'active');
    assert.equal(state.elements.cliInput.value, 'draft');
    assert.equal(state.calls.alerts.length, 1);
    assert.equal(state.api.state().deleting, false);
    assert.equal(state.elements.cliInput.disabled, false);
  }
});

test('deletion serializes UI actions and prevents duplicate requests', async () => {
  let finish;
  const pending = new Promise(resolve => { finish = resolve; });
  const state = fixture(url => url.endsWith('/delete') ? pending : response(200, { sessions:[] }));
  const deletion = state.api.remove('active', 'Example');
  assert.equal(state.api.state().deleting, true);
  assert.equal(state.elements.cliInput.disabled, true);
  await state.api.switchSession('other');
  await state.api.newSession();
  await state.api.remove('other', 'Other');
  assert.equal(state.api.state().id, 'active');
  assert.equal(state.calls.requests.length, 1);
  finish(response(200, { ok:true }));
  await deletion;
  assert.equal(state.api.state().id, 'fresh');
  assert.equal(state.buttons().every(button => !button.disabled), true);
});

test('an executing request prevents deletion before confirmation or network access', async () => {
  const state = fixture(() => { throw new Error('Unexpected fetch'); });
  state.api.setBusy(true);
  await state.api.remove('active', 'Example');
  assert.equal(state.calls.requests.length, 0);
});

test('sidebar renders accessible sibling delete buttons, not nested buttons', async () => {
  const state = fixture(() => response(200, { sessions:[{ id:'active', topic:'<unsafe>', turns:2 }] }));
  await state.api.list();
  const row = state.elements.cliSessions.children[0];
  assert.equal(row.tag, 'div');
  assert.equal(row.children.length, 2);
  assert.equal(row.children[0].tag, 'button');
  assert.equal(row.children[1].tag, 'button');
  assert.equal(row.children[1].attributes['aria-label'], 'Delete: <unsafe>');
});

test('late sidebar responses cannot bring back a deleted conversation', async () => {
  let finish;
  const first = new Promise(resolve => { finish = resolve; });
  let requests = 0;
  const state = fixture(() => ++requests === 1 ? first : response(200, { sessions:[] }));
  const stale = state.api.list();
  await state.api.list();
  finish(response(200, { sessions:[{ id:'deleted', topic:'Old', turns:1 }] }));
  await stale;
  assert.equal(state.elements.cliSessions.children.length, 0);
});

test('late transcript responses cannot restore a deleted current conversation', async () => {
  let finish;
  const pending = new Promise(resolve => { finish = resolve; });
  const state = fixture(() => pending, true, true);
  const stale = state.api.transcript();
  state.api.setSession('fresh');
  finish(response(200, { aiSessionId:'active', messages:[] }));
  await stale;
  assert.equal(state.api.state().id, 'fresh');
  assert.equal(state.elements.cliOut.html, undefined);
});
