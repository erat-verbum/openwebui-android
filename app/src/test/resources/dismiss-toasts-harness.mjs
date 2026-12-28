import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const [scriptPath] = process.argv.slice(2);
const source = fs.readFileSync(scriptPath, 'utf8');

let now = 0;
let nextTimerId = 1;
const timers = [];
let toasts = [];
let observerCallback = null;
let observerDisconnected = false;

function setTimeoutFn(fn, delay = 0) {
  const entry = { id: nextTimerId++, at: now + Math.max(0, Number(delay) || 0), fn, cancelled: false };
  timers.push(entry);
  return entry.id;
}
function clearTimeoutFn(id) {
  for (const entry of timers) if (entry.id === id) entry.cancelled = true;
}
function runTo(limit) {
  while (true) {
    let nextIndex = -1;
    for (let i = 0; i < timers.length; i++) {
      const entry = timers[i];
      if (entry.cancelled || entry.at > limit) continue;
      if (
        nextIndex < 0 ||
        entry.at < timers[nextIndex].at ||
        (entry.at === timers[nextIndex].at && entry.id < timers[nextIndex].id)
      ) {
        nextIndex = i;
      }
    }
    if (nextIndex < 0) break;
    const job = timers.splice(nextIndex, 1)[0];
    now = job.at;
    job.fn();
  }
  now = limit;
}

function removeToast(toast) {
  toasts = toasts.filter((candidate) => candidate !== toast);
}

function makeToast({ hasButton }) {
  const toast = {
    clicks: 0,
    querySelector(selector) {
      if (!hasButton || selector !== 'button[aria-label]') return null;
      return {
        click() {
          toast.clicks++;
          removeToast(toast);
        },
      };
    },
    closest(selector) {
      if (selector !== '[data-sonner-toast]') return null;
      const outer = {
        parentNode: {
          removeChild() {
            removeToast(toast);
          },
        },
      };
      return outer;
    },
  };
  return toast;
}

class FakeMutationObserver {
  constructor(callback) {
    observerCallback = callback;
  }
  observe() {}
  disconnect() {
    observerDisconnected = true;
  }
}

const document = {
  body: {},
  querySelectorAll(selector) {
    if (selector !== '[data-toast-custom]') return [];
    return toasts.slice();
  },
  addEventListener() {},
};
const sandbox = {
  document,
  window: {},
  Date: { now: () => now },
  setTimeout: setTimeoutFn,
  clearTimeout: clearTimeoutFn,
  MutationObserver: FakeMutationObserver,
};
sandbox.window = sandbox;

const first = makeToast({ hasButton: true });
const second = makeToast({ hasButton: false });
toasts = [first, second];

vm.runInNewContext(source, sandbox, { filename: 'dismiss-toasts.js' });

assert.equal(toasts.length, 0, 'existing Open WebUI notification toasts must be dismissed');
assert.equal(first.clicks, 1, 'toast close button should be clicked when present');
assert.ok(observerCallback, 'MutationObserver should watch for delayed toasts');
assert.equal(observerDisconnected, false);

const delayed = makeToast({ hasButton: true });
toasts = [delayed];
observerCallback([]);
runTo(60);
assert.equal(toasts.length, 0, 'delayed notification toast should be dismissed');
assert.equal(delayed.clicks, 1);
assert.equal(observerDisconnected, false);

runTo(20000);
assert.equal(observerDisconnected, true, 'observer should stop after the time window');

const late = makeToast({ hasButton: true });
toasts = [late];
observerCallback([]);
runTo(30000);
assert.equal(toasts.length, 1, 'observer must ignore toasts after the time window');

console.log('ALL OK');
