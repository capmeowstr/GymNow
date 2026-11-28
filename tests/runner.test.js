const { test } = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');
const root = path.join(__dirname, '..');
const script = fs.readFileSync(path.join(root, 'assets/booking-engine.js'), 'utf8') + '\n' +
  fs.readFileSync(path.join(root, 'assets/runner.js'), 'utf8');
const directory = require('../assets/outlets.json');
function fixture({
  outlet = 'AGRKHG01', gymName = 'Keat Hong', unauthenticated = false,
  entryOnly = false, bookings = () => [], anotherMatchingPass = false, failSlots = false
} = {}) {
  const calls = [], events = [], listeners = new Map(), storage = new Map();
  let created = false, signedIn = !unauthenticated;
  const now = Date.now();
  const start = new Date(now - 60000).toISOString(), end = new Date(now + 60000).toISOString();
  const currentBooking = {
    id: 'booking-b', time_start: start, time_end: end, purpose_type: 'gym-time',
    booking_slot: { outlet_id: outlet }
  };
  const location = { origin: 'https://arkkies.com' };
  const window = {
    addEventListener: (name, cb) => listeners.set(name, cb),
    removeEventListener: name => listeners.delete(name),
  };
  Object.defineProperty(location, 'href', {set: value => {
    const url = new URL(value);
    const event = {type:url.searchParams.get('type'), value:url.searchParams.get('value')};
    if (url.searchParams.has('ends-at')) event.endsAt = Number(url.searchParams.get('ends-at'));
    events.push(event);
    if (event.type === 'passes') {
      const token = url.searchParams.get('token');
      queueMicrotask(() => listeners.get('gym-now-pass')({detail:{token,id:'subscription-b'}}));
    }
  }});
  const context = vm.createContext({
    GYM_NOW_CONFIG: {outlet,gymName,passId:'',token:'run-token',entryOnly},
    location,window,Date,AbortController,setTimeout,clearTimeout,encodeURIComponent,
    localStorage:{getItem:k=>storage.get(k)||null,setItem:(k,v)=>storage.set(k,v),removeItem:k=>storage.delete(k)},
    fetch: async (url, options) => {
      calls.push({url,options});
      let result = {};
      if (url.endsWith('/sessions/whoami')) {
        if (!signedIn) return {ok:false,status:401};
        result = {identity:{id:'mock-user-b'}};
      } else if (url.endsWith('/subscription/active')) {
        const pass = {name:'Annual gym plan',access_type:'gym-access',allowed_bookings_at:outlet};
        const otherOutlet = outlet === 'AGRBIS01' ? 'AGRKHG01' : 'AGRBIS01';
        result = {active_subscriptions:[
          {subscription:{id:'subscription-other'},pass:{...pass,allowed_bookings_at:otherOutlet}},
          {subscription:{id:'subscription-b'},pass},
        ]};
        if (anotherMatchingPass) result.active_subscriptions.push({subscription:{id:'subscription-c'},pass});
      } else if (url.includes('/slot/destination/')) {
        if (failSlots) throw new TypeError('Failed to fetch');
        const slot = {id:'slot-' + outlet,outlet_id:outlet,type:'gym-time',requires:'gym-access'};
        result = {selections:[{selection_date_time_start:start,selection_date_time_end:new Date(now + 3600000).toISOString(),slot}]};
      } else if (url.endsWith('/booking')) {
        if (options.method === 'POST') created = true;
        else result = {bookings: created ? [currentBooking] : bookings(currentBooking)};
      } else throw new Error('Unexpected endpoint');
      return {ok:true,status:200,text:async()=>JSON.stringify(result)};
    }
  });
  return {
    context, calls, events, endsAt: Date.parse(end),
    finishWebsiteSignIn() {
      signedIn = true;
      delete window.__gymNowJobToken;
    }
  };
}
test('composed Android script selects a native pass, books once, and emits the verified booking ID and actual end time', async () => {
  const f = fixture({ anotherMatchingPass: true }); await vm.runInContext(script,f.context);
  assert.equal(f.calls.filter(c=>c.options.method==='POST').length,1);
  assert.ok(f.events.some(e=>e.type==='passes'));
  assert.deepEqual(f.events.filter(e=>e.type==='done'),[{type:'done',value:'booking-b',endsAt:f.endsAt}]);
  assert.ok(f.calls.every(c=>c.url.startsWith('https://api.arkkies.com/v2/') && c.options.credentials==='include'));
  assert.ok(f.calls.every(c=>c.options.headers['X-Ark-Outlet']==='AGRKHG01'));
});
test('composed Android script requests official sign-in when the session expires, without posting a booking', async () => {
  const f = fixture({ unauthenticated: true }); await vm.runInContext(script,f.context);
  assert.ok(f.events.some(e=>e.type==='auth'));
  assert.equal(f.calls.filter(c=>c.options.method==='POST').length,0);
});
test('reopening the app reuses the verified booking without posting again', async () => {
  const f = fixture();
  await vm.runInContext(script, f.context);
  f.context.GYM_NOW_CONFIG.token = 'reopen-token';
  await vm.runInContext(script, f.context);
  assert.equal(f.calls.filter(c => c.options.method === 'POST').length, 1);
  assert.deepEqual(f.events.filter(e => e.type === 'done').map(e => e.value), ['booking-b', 'booking-b']);
});
test('a session for a different account cannot book using a saved login account', async () => {
  const f = fixture(); f.context.GYM_NOW_CONFIG.expectedIdentity = 'saved-user-a';
  await vm.runInContext(script, f.context);
  assert.ok(f.events.some(e => e.type === 'error' && e.value.includes('different Ark account')));
  assert.equal(f.calls.length, 1);
  assert.equal(f.calls.filter(c => c.options.method === 'POST').length, 0);
});
test('Entry only opens the verified current booking with two GETs', async () => {
  const f = fixture({ entryOnly: true, bookings: booking => [booking] });
  await vm.runInContext(script, f.context);
  assert.deepEqual(f.calls.map(c => c.options.method), ['GET', 'GET']);
  assert.deepEqual(f.events.filter(e => e.type === 'done'), [{ type: 'done', value: 'booking-b', endsAt: f.endsAt }]);
});
test('Entry only reports no booking for expired, future, and other-gym bookings without booking', async () => {
  const f = fixture({
    entryOnly: true,
    bookings: booking => [
      { ...booking, time_start: new Date(Date.now() - 3600000).toISOString(), time_end: booking.time_start },
      { ...booking, time_start: booking.time_end, time_end: new Date(Date.now() + 3600000).toISOString() },
      { ...booking, booking_slot: { outlet_id: 'AGRBIS01' } }
    ]
  });
  await vm.runInContext(script, f.context);
  assert.deepEqual(f.calls.map(c => c.options.method), ['GET', 'GET']);
  assert.equal(f.events.at(-1).type, 'no-booking');
  assert.ok(f.events.every(e => e.type !== 'done' && e.type !== 'passes'));
});
test('Entry only stays read-only after an expired session is signed in again', async () => {
  const f = fixture({ entryOnly: true, unauthenticated: true });
  await vm.runInContext(script, f.context);
  assert.equal(f.events.at(-1).type, 'auth');
  f.finishWebsiteSignIn();
  await vm.runInContext(script, f.context);
  assert.deepEqual(f.calls.map(c => c.options.method), ['GET', 'GET', 'GET']);
  assert.equal(f.events.at(-1).type, 'no-booking');
});

test('the directory contains exactly the 19 official Ark Grit name and ID pairs', () => {
  // Snapshot of the Ark Grit section of https://arkkies.com/app.bundle.js.
  // Ark's app says Geylang and its public site calls the branch Geylang West.
  const expected = {
    'Bishan': 'AGRBIS01',
    'Bishan North': 'AGRBSN01',
    'Buangkok': 'AGRBGK01',
    'Choa Chu Kang': 'AGRCCK01',
    'Downtown East': 'AGRDTE01',
    'Farrer Park': 'AGRFRP01',
    'Fuchun': 'AGRFCN01',
    'Geylang West': 'AGRGYL01',
    'Hougang 422': 'AGRHUG02',
    'Hougang 423': 'AGRHUG01',
    'Jurong Spring CC': 'AMOJSC01',
    'Jurong West 722': 'AGRJUR01',
    'Jurong West 724': 'AGRJUR02',
    'Keat Hong': 'AGRKHG01',
    'Marymount': 'AGRMRM01',
    'Serangoon North 533': 'AGRSRN02',
    'Serangoon North 534': 'AGRSRN01',
    'Telok Ayer': 'AGRTLA01',
    'Woodlands': 'AGRWDL01',
  };
  assert.equal(directory.length, 19);
  assert.equal(new Set(directory.map(gym => gym.id)).size, 19);
  assert.ok(directory.every(gym => /^[A-Z0-9]{6,16}$/.test(gym.id)));
  assert.deepEqual(Object.fromEntries(directory.map(gym => [gym.name, gym.id])), expected);
});

for (const { id: outlet, name: gymName } of directory) {
  test('uses the selected outlet, subscription and slot for ' + gymName, async () => {
    const otherOutlet = outlet === 'AGRBIS01' ? 'AGRKHG01' : 'AGRBIS01';
    const f = fixture({
      outlet, gymName,
      bookings: booking => [{ ...booking, id: 'other-booking', booking_slot: { outlet_id: otherOutlet } }]
    });
    f.context.GYM_NOW_CONFIG.passId = 'subscription-other';
    await vm.runInContext(script, f.context);
    await vm.runInContext(script, f.context);
    assert.ok(f.calls.every(call => call.options.headers['X-Ark-Outlet'] === outlet));
    assert.equal(f.calls.filter(call => call.url.includes('/slot/destination/' + outlet + '/')).length, 1);
    const posts = f.calls.filter(call => call.options.method === 'POST');
    assert.equal(posts.length, 1);
    const body = JSON.parse(posts[0].options.body);
    assert.equal(body.booking_slot_id, 'slot-' + outlet);
    assert.deepEqual(body.corresponding_item_ids, ['subscription-b']);
    assert.equal(f.events.filter(event => event.type === 'passes').length, 0);
    assert.deepEqual(f.events.filter(event => event.type === 'done').map(event => event.value), ['booking-b']);
  });
}

test('a slot lookup network error gives a retry message without a booking submission', async () => {
  const f = fixture({ failSlots: true });
  await vm.runInContext(script, f.context);
  assert.ok(f.calls.every(call => call.options.method === 'GET'));
  assert.deepEqual(f.events.at(-1), {
    type: 'error', value: 'Could not connect to Ark. Check your connection and try again.'
  });
});
