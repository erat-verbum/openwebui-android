import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const [scriptPath] = process.argv.slice(2);
const source = fs.readFileSync(scriptPath, 'utf8');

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
            toast._remove();
          },
        };
      }
      return null;
    },
    closest(selector) {
      if (selector !== '[data-sonner-toast]') return null;
      return {
        parentNode: {
          removeChild() {
            toast._remove();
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
    this.callback = callback;
    this.root = null;
    this.options = null;
    this.disconnected = false;
  }
  observe(root, options) {
    this.root = root;
    this.options = options;
  }
  disconnect() {
    this.disconnected = true;
  }
  trigger(records = []) {
    this.callback(records);
  }
}

function createScenario({ toasterPresent }) {
  let toasts = [];
  let styles = [];
  const observers = [];
  const body = { tagName: 'BODY' };
  const toaster = {
    tagName: 'OL',
    querySelectorAll(selector) {
      return selector === '[data-toast-custom]' ? toasts.slice() : [];
    },
  };
  function makeToastInScenario(opts) {
    const toast = makeToast(opts);
    toast._remove = () => {
      toasts = toasts.filter((candidate) => candidate !== toast);
    };
    return toast;
  }
  const document = {
    readyState: 'complete',
    body,
    head: {
      appendChild(node) {
        styles.push(node);
      },
    },
    createElement(tag) {
      assert.equal(tag, 'style');
      return { id: '', textContent: '' };
    },
    getElementById(id) {
      return styles.find((style) => style.id === id) || null;
    },
    querySelector(selector) {
      if (selector === '[data-sonner-toaster]') return toasterPresent ? toaster : null;
      return null;
    },
    querySelectorAll(selector) {
      return selector === '[data-toast-custom]' ? toasts.slice() : [];
    },
    addEventListener() {},
  };
  const sandbox = {
    document,
    window: {},
    MutationObserver: class extends FakeMutationObserver {
      constructor(callback) {
        super(callback);
        observers.push(this);
      }
    },
  };
  sandbox.window = sandbox;
  vm.runInNewContext(source, sandbox, { filename: 'suppress-toasts.js' });
  return {
    document,
    observers,
    styles,
    toaster,
    addToast(opts) {
      const toast = makeToastInScenario(opts);
      toasts.push(toast);
      return toast;
    },
    toasts: () => toasts.slice(),
    setToasterPresent: (value) => {
      toasterPresent = value;
    },
  };
}

// Scenario 1: toaster already mounted at document start.
const env = createScenario({ toasterPresent: true });
assert.equal(env.styles.length, 1, 'suppress-toasts CSS must be injected once');
assert.equal(env.styles[0].id, 'owui-android-suppress-toasts');
assert.ok(env.styles[0].textContent.includes('[data-toast-custom]{display:none !important;}'));
assert.ok(env.styles[0].textContent.includes('[data-sonner-toast]:has([data-toast-custom])'));
assert.equal(env.observers.length, 1, 'only the toast container should be observed');

const toasterObserver = env.observers[0];
assert.equal(toasterObserver.root, env.toaster);
assert.equal(toasterObserver.options.childList, true);
assert.equal(Boolean(toasterObserver.options.subtree), false, 'toast observer must not watch a subtree');
assert.equal(toasterObserver.disconnected, false, 'observer must remain active without a time limit');

const existing = env.addToast({ hasButton: true });
// Existing toasts were present before the observer attached; dismiss one injected directly.
toasterObserver.trigger([{ addedNodes: [wrapperWith(existing)] }]);
assert.equal(env.toasts().length, 0, 'injected wrapped notification toast must be dismissed');
assert.equal(existing.clicks, 1, 'close button should be clicked when present');
assert.equal(existing.style.display, 'none', 'toast is hidden immediately to avoid a flash');

const nested = env.addToast({ hasButton: true });
toasterObserver.trigger([{ addedNodes: [wrapperWith(nested)] }]);
assert.equal(env.toasts().length, 0, 'new toast inserted into toaster must be dismissed');
assert.equal(nested.clicks, 1);

const direct = env.addToast({ hasButton: false });
toasterObserver.trigger([{ addedNodes: [direct] }]);
assert.equal(env.toasts().length, 0, 'toast without a close button falls back to DOM removal');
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
toasterObserver.trigger([{ addedNodes: [textNode, unrelated] }]);
assert.equal(toasterObserver.disconnected, false);

const later = env.addToast({ hasButton: true });
toasterObserver.trigger([{ addedNodes: [later] }]);
assert.equal(env.toasts().length, 0, 'observer must still dismiss toasts later');
assert.equal(later.clicks, 1);

// Scenario 2: toaster portal mounts after the hook runs.
const late = createScenario({ toasterPresent: false });
assert.equal(late.observers.length, 1, 'body observer should wait for the toaster portal');
const bodyObserver = late.observers[0];
assert.equal(bodyObserver.root, late.document.body);
assert.equal(bodyObserver.options.childList, true);
assert.equal(Boolean(bodyObserver.options.subtree), false, 'waiting observer must not watch body subtree');

late.setToasterPresent(true);
bodyObserver.trigger();
assert.equal(bodyObserver.disconnected, true, 'body observer must disconnect once toaster is attached');
assert.equal(late.observers.length, 2, 'toaster-scoped observer should attach after portal mounts');
const lateToasterObserver = late.observers[1];
assert.equal(lateToasterObserver.root, late.toaster);
assert.equal(lateToasterObserver.options.childList, true);
assert.equal(Boolean(lateToasterObserver.options.subtree), false);

const lateToast = late.addToast({ hasButton: true });
lateToasterObserver.trigger([{ addedNodes: [lateToast] }]);
assert.equal(late.toasts().length, 0, 'late-mounted toaster toasts must be dismissed');
assert.equal(lateToast.clicks, 1);

console.log('ALL OK');
