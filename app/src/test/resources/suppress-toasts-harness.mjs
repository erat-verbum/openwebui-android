import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const [scriptPath] = process.argv.slice(2);
const source = fs.readFileSync(scriptPath, 'utf8');

let toasts = [];
let observerCallback = null;
let observerDisconnected = false;
let observedRoot = null;
let observedOptions = null;

function removeToast(toast) {
  toasts = toasts.filter((candidate) => candidate !== toast);
}

function makeToast({ hasButton }) {
  const toast = {
    nodeType: 1,
    clicks: 0,
    style: {},
    matches(selector) {
      return selector === '[data-toast-custom]';
    },
    querySelector(selector) {
      if (selector === 'button[aria-label]' && hasButton) {
        return {
          click() {
            toast.clicks++;
            removeToast(toast);
          },
        };
      }
      if (selector === '[data-toast-custom]') return null;
      return null;
    },
    closest(selector) {
      if (selector !== '[data-sonner-toast]') return null;
      return {
        parentNode: {
          removeChild() {
            removeToast(toast);
          },
        },
      };
    },
  };
  return toast;
}

function wrapperWith(toast) {
  return {
    nodeType: 1,
    matches() {
      return false;
    },
    querySelector(selector) {
      return selector === '[data-toast-custom]' ? toast : null;
    },
  };
}

class FakeMutationObserver {
  constructor(callback) {
    observerCallback = callback;
  }
  observe(root, options) {
    observedRoot = root;
    observedOptions = options;
  }
  disconnect() {
    observerDisconnected = true;
  }
}

const document = {
  readyState: 'complete',
  body: { tagName: 'BODY' },
  querySelectorAll(selector) {
    if (selector !== '[data-toast-custom]') return [];
    return toasts.slice();
  },
  addEventListener() {},
};
const sandbox = {
  document,
  window: {},
  MutationObserver: FakeMutationObserver,
};
sandbox.window = sandbox;

const existing = makeToast({ hasButton: true });
toasts = [existing];

vm.runInNewContext(source, sandbox, { filename: 'suppress-toasts.js' });

assert.equal(toasts.length, 0, 'existing Open WebUI notification toasts must be dismissed');
assert.equal(existing.clicks, 1, 'close button should be clicked when present');
assert.ok(observerCallback, 'MutationObserver should watch the document body');
assert.equal(observedRoot, document.body);
assert.equal(observedOptions.childList, true);
assert.equal(observedOptions.subtree, true);
assert.equal(observerDisconnected, false, 'observer must remain active without a time limit');

const nested = makeToast({ hasButton: true });
toasts = [nested];
observerCallback([{ addedNodes: [wrapperWith(nested)] }]);
assert.equal(toasts.length, 0, 'newly injected wrapped notification toast must be dismissed');
assert.equal(nested.clicks, 1);
assert.equal(nested.style.display, 'none', 'toast is hidden immediately to avoid a flash');

const direct = makeToast({ hasButton: false });
toasts = [direct];
observerCallback([{ addedNodes: [direct] }]);
assert.equal(toasts.length, 0, 'toast without a close button falls back to DOM removal');
assert.equal(direct.style.display, 'none');

const textNode = { nodeType: 3 };
const unrelated = {
  nodeType: 1,
  matches() {
    return false;
  },
  querySelector() {
    return null;
  },
};
observerCallback([{ addedNodes: [textNode, unrelated] }]);
assert.equal(observerDisconnected, false);

const later = makeToast({ hasButton: true });
toasts = [later];
observerCallback([{ addedNodes: [later] }]);
assert.equal(toasts.length, 0, 'observer must still dismiss toasts later');
assert.equal(later.clicks, 1);

console.log('ALL OK');
