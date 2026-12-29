import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const [hookRootPath, hookSubpathPath, webOnlyDocStartPath] = process.argv.slice(2);
const hookRoot = fs.readFileSync(hookRootPath, 'utf8');
const hookSubpath = fs.readFileSync(hookSubpathPath, 'utf8');
const webOnlyDocStart = fs.readFileSync(webOnlyDocStartPath, 'utf8');

class FakeElement {
  constructor(tagName, attrs = {}, text = '') {
    this.tagName = tagName.toUpperCase();
    this.attributes = {};
    for (const [k, v] of Object.entries(attrs)) this.attributes[k] = String(v);
    this.children = [];
    this.parentNode = null;
    this._text = text;
    this._innerHTML = '';
    this.listeners = {};
  }
  get innerHTML() { return this._innerHTML; }
  set innerHTML(v) { this._innerHTML = String(v); this.children = []; }
  getAttribute(name) {
    return Object.prototype.hasOwnProperty.call(this.attributes, name) ? this.attributes[name] : null;
  }
  setAttribute(name, value) { this.attributes[name] = String(value); }
  removeAttribute(name) { delete this.attributes[name]; }
  get id() { return this.attributes.id || ''; }
  set id(v) { this.attributes.id = String(v); }
  get className() { return this.attributes.class || ''; }
  set className(v) { this.attributes.class = String(v); }
  get textContent() {
    if (this.children.length === 0) return this._text;
    return this._text + this.children.map((c) => c.textContent).join('');
  }
  set textContent(v) { this._text = String(v); this.children = []; }
  get firstElementChild() { return this.children[0] || null; }
  get previousElementSibling() {
    if (!this.parentNode) return null;
    const i = this.parentNode.children.indexOf(this);
    return i > 0 ? this.parentNode.children[i - 1] : null;
  }
  get nextElementSibling() {
    if (!this.parentNode) return null;
    const i = this.parentNode.children.indexOf(this);
    return i >= 0 && i < this.parentNode.children.length - 1 ? this.parentNode.children[i + 1] : null;
  }
  appendChild(child) { return this.insertBefore(child, null); }
  insertBefore(child, ref) {
    if (child.parentNode) child.parentNode.removeChild(child);
    child.parentNode = this;
    const idx = ref ? this.children.indexOf(ref) : -1;
    if (idx >= 0) this.children.splice(idx, 0, child);
    else this.children.push(child);
    return child;
  }
  removeChild(child) {
    const i = this.children.indexOf(child);
    if (i >= 0) {
      this.children.splice(i, 1);
      child.parentNode = null;
    }
    return child;
  }
  addEventListener(type, fn) { (this.listeners[type] ||= []).push(fn); }
  cloneNode(deep) {
    const c = new FakeElement(this.tagName, this.attributes, this._text);
    c._innerHTML = this._innerHTML;
    if (deep) for (const child of this.children) c.appendChild(child.cloneNode(true));
    return c;
  }
  querySelector(selector) { return queryAll(this, selector)[0] || null; }
  querySelectorAll(selector) { return queryAll(this, selector); }
  closest(selector) {
    let current = this;
    while (current) {
      if (current.tagName && matches(current, selector)) return current;
      current = current.parentNode;
    }
    return null;
  }
}

function descendants(root) {
  const out = [];
  const walk = (node) => {
    for (const child of node.children) {
      out.push(child);
      walk(child);
    }
  };
  walk(root);
  return out;
}

function hasAncestorClass(node, className) {
  let current = node.parentNode;
  while (current) {
    if ((current.className || '').split(/\s+/).includes(className)) return true;
    current = current.parentNode;
  }
  return false;
}

function matches(node, selector) {
  const s = selector.trim();
  if (/^[a-zA-Z]+$/.test(s)) return node.tagName === s.toUpperCase();
  if (s === 'div.truncate') {
    return node.tagName === 'DIV' && (node.className || '').split(/\s+/).includes('truncate');
  }
  if (s === '.app-dropdown-menu button[role="menuitem"]') {
    return node.tagName === 'BUTTON' &&
      node.getAttribute('role') === 'menuitem' &&
      hasAncestorClass(node, 'app-dropdown-menu');
  }
  const attrMatch = /^\[([^=\]]+)="([^"]*)"\]$/.exec(s);
  if (attrMatch) return node.getAttribute(attrMatch[1]) === attrMatch[2];
  return false;
}

function queryAll(root, selector) {
  return descendants(root).filter((node) => matches(node, selector));
}

function makeMenuDom() {
  const body = new FakeElement('BODY');
  const menu = new FakeElement('DIV', { class: 'app-dropdown-menu' });
  const profile = new FakeElement('BUTTON', { role: 'menuitem', type: 'button' });
  profile.appendChild(new FakeElement('IMG', { src: '/api/v1/users/user-1/profile/image' }));
  profile.appendChild(new FakeElement('DIV', { class: 'self-center' }, 'L'));
  profile.appendChild(new FakeElement('DIV', { class: 'self-center truncate' }, 'Laurent'));
  const settings = new FakeElement('BUTTON', { role: 'menuitem', type: 'button' });
  const icon = new FakeElement('DIV', { class: 'self-center' });
  icon.appendChild(new FakeElement('SVG'));
  settings.appendChild(icon);
  settings.appendChild(new FakeElement('DIV', { class: ' self-center truncate' }, 'Settings'));
  settings.appendChild(new FakeElement('SPAN', {}, 'Ctrl+K'));
  const signOut = new FakeElement('BUTTON', { role: 'menuitem', type: 'button' });
  signOut.appendChild(new FakeElement('DIV', { class: 'self-center' }));
  signOut.appendChild(new FakeElement('DIV', { class: ' self-center truncate' }, 'Sign Out'));
  menu.appendChild(profile);
  menu.appendChild(settings);
  menu.appendChild(signOut);
  body.appendChild(menu);
  return { body, menu, profile, settings };
}

function runScript(code, pathname) {
  const dom = makeMenuDom();
  const observers = [];
  const dispatchedEvents = [];
  const windowListeners = {};
  const location = {
    pathname,
    _href: 'https://open-webui.repond.org/',
    get href() { return this._href; },
    set href(v) { this._href = String(v); },
  };
  class FakeKeyboardEvent {
    constructor(type, init = {}) {
      this.type = type;
      this.key = init.key;
      this.bubbles = !!init.bubbles;
    }
  }
  class FakeMutationObserver {
    constructor(cb) { this.cb = cb; observers.push(this); }
    observe() {}
    trigger() { this.cb([]); }
  }
  const document = {
    readyState: 'complete',
    body: dom.body,
    documentElement: dom.body,
    listeners: {},
    addEventListener(type, fn) { (this.listeners[type] ||= []).push(fn); },
    querySelectorAll(selector) { return queryAll(dom.body, selector); },
    querySelector(selector) { return queryAll(dom.body, selector)[0] || null; },
    createElement(tag) { return new FakeElement(tag); },
  };
  const sandbox = {
    document,
    location,
    KeyboardEvent: FakeKeyboardEvent,
    MutationObserver: FakeMutationObserver,
    requestAnimationFrame(cb) { cb(0); return 1; },
    setTimeout(cb) { cb(); return 1; },
    clearTimeout() {},
    console,
    addEventListener(type, fn) { (windowListeners[type] ||= []).push(fn); },
    dispatchEvent(event) {
      dispatchedEvents.push(event);
      for (const fn of windowListeners[event.type] || []) fn(event);
      return true;
    },
  };
  sandbox.window = sandbox;
  vm.runInNewContext(code, sandbox, { filename: 'injected-hook.js' });
  return { ...dom, document, observers, dispatchedEvents, location, querySelectorAll: (s) => queryAll(dom.body, s) };
}

function assertHookBehavior(env) {
  const injectedSelector = '[data-owui-android-app-settings="true"]';
  let items = env.querySelectorAll(injectedSelector);
  assert.equal(items.length, 1, 'expected exactly one injected settings item');
  const item = items[0];
  assert.equal(item.nextElementSibling, env.settings, 'item must be immediately above Settings');
  assert.equal(item.getAttribute('role'), 'menuitem');
  assert.equal(item.getAttribute('type'), 'button');
  assert.equal(item.id, 'owui-android-app-settings');
  const label = item.querySelector('div.truncate');
  assert.equal(label.textContent.trim(), 'Android App Settings');
  assert.match(item.firstElementChild.innerHTML, /<svg/);
  assert.equal(item.children.length, 2, 'hotkey hint should be removed');

  // Profile-menu trigger clicks schedule retries; they must not duplicate the item.
  function dispatchDocument(type, event = {}) {
    for (const fn of env.document.listeners[type] || []) fn(event);
  }
  const profileTrigger = env.profile.querySelector('img');
  dispatchDocument('click', { target: profileTrigger });
  items = env.querySelectorAll(injectedSelector);
  assert.equal(items.length, 1, 'menu retries must not duplicate the item');

  // Other clicks (for example the sidebar toggle) must not schedule DOM scans/insertion.
  env.body.removeChild(env.menu);
  const unrelatedClick = env.document.createElement('button');
  env.body.appendChild(unrelatedClick);
  dispatchDocument('click', { target: unrelatedClick });
  assert.equal(env.querySelectorAll(injectedSelector).length, 0, 'non-profile clicks must not inject/scan');
  env.body.removeChild(unrelatedClick);
  env.body.appendChild(env.menu);

  // Clicking closes the popup with Escape and navigates to the internal settings deep link.
  let prevented = false;
  let stopped = false;
  const clickEvent = {
    preventDefault() { prevented = true; },
    stopPropagation() { stopped = true; },
  };
  for (const fn of item.listeners.click || []) fn(clickEvent);
  assert.equal(prevented, true);
  assert.equal(stopped, true);
  assert.equal(env.location.href, 'openwebui-android://settings');
  assert.ok(env.dispatchedEvents.some((e) => e.type === 'keydown' && e.key === 'Escape'));

  // Reopening the profile menu produces a new DOM; the profile-trigger click re-inserts before Settings.
  env.body.removeChild(env.menu);
  const reopened = makeMenuDom();
  env.body.appendChild(reopened.menu);
  env.settings = reopened.settings;
  env.menu = reopened.menu;
  env.profile = reopened.profile;
  dispatchDocument('click', { target: reopened.profile.querySelector('img') });
  items = env.querySelectorAll(injectedSelector);
  assert.equal(items.length, 1, 'reopened menu must get exactly one injected item');
  assert.equal(items[0].nextElementSibling, reopened.settings);
  assert.equal(env.observers.length, 0, 'menu hook must not keep a global MutationObserver');
}

// 1. Root deployment hook behavior.
assertHookBehavior(runScript(hookRoot, '/'));

// 2. Web-only document-start script contains only the menu hook and works without a bridge.
const webOnlyEnv = runScript(webOnlyDocStart, '/');
assert.equal(webOnlyEnv.querySelectorAll('[data-owui-android-app-settings="true"]').length, 1);
assert.equal(typeof webOnlyEnv.__owuiNative, 'undefined');

// 3. Base-path gating: a subpath hook must not touch a page outside that base path.
const subpathEnv = runScript(hookSubpath, '/');
assert.equal(
  subpathEnv.querySelectorAll('[data-owui-android-app-settings="true"]').length,
  0,
  'hook must not install outside its base path',
);

console.log('ALL OK');
