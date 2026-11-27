const { test } = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');
const root = path.join(__dirname, '..');
const script = fs.readFileSync(path.join(root, 'assets/booking-engine.js'), 'utf8') + '\n' +
  fs.readFileSync(path.join(root, 'assets/runner.js'), 'utf8');
function fixture({ unauthenticated = false, entryOnly = false, bookings = () => [] } = {}) {
  const calls = [], events = [], listeners = new Map(), storage = new Map();
  let created = false, signedIn = !unauthenticated;
  const now = Date.now();
  const start = new Date(now - 60000).toISOString(), end = new Date(now + 60000).toISOString();
  const currentBooking = {
    id: 'booking-b', time_start: start, time_end: end, purpose_type: 'gym-time',
    booking_slot: { outlet_id: 'AGRKHG01' }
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
    GYM_NOW_CONFIG: {outlet:'AGRKHG01',gymName:'Keat Hong',passId:'',token:'run-token',entryOnly},
    location,window,Date,AbortController,setTimeout,clearTimeout,encodeURIComponent,
    localStorage:{getItem:k=>storage.get(k)||null,setItem:(k,v)=>storage.set(k,v),removeItem:k=>storage.delete(k)},
    fetch: async (url, options) => {
      calls.push({url,options});
      let result = {};
      if (url.endsWith('/sessions/whoami')) {
        if (!signedIn) return {ok:false,status:401};
        result = {identity:{id:'mock-user-b'}};
      } else if (url.endsWith('/subscription/active')) {
        result = {active_subscriptions:[{subscription:{id:'subscription-b'},pass:{name:'Annual gym plan',access_type:'gym-access',allowed_bookings_at:'AGRKHG01'}}]};
      } else if (url.includes('/slot/destination/')) {
        result = {selections:[{selection_date_time_start:start,selection_date_time_end:new Date(now + 3600000).toISOString(),slot:{id:'slot-b',outlet_id:'AGRKHG01',type:'gym-time',requires:'gym-access'}}]};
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
  const f = fixture(); await vm.runInContext(script,f.context);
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
