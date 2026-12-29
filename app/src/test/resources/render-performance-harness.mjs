import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const [rootPath, subpathPath] = process.argv.slice(2);
const rootSource = fs.readFileSync(rootPath, 'utf8');
const subpathSource = fs.readFileSync(subpathPath, 'utf8');

function run(source, pathname, dropdowns = []) {
  const styles = [];
  const listeners = {};
  const document = {
    documentElement: { appendChild(node) { styles.push(node); } },
    head: null,
    body: null,
    dropdowns,
    getElementById(id) { return styles.find((s) => s.id === id) || null; },
    createElement(tag) {
      assert.equal(tag, 'style');
      return { id: '', textContent: '' };
    },
    querySelectorAll(selector) {
      return selector === '[data-dropdown]' ? dropdowns : [];
    },
    addEventListener() {},
  };
  const window = {
    document,
    location: { pathname },
    addEventListener(type, fn, capture) {
      (listeners[type] ||= []).push({ fn, capture });
    },
  };
  const sandbox = { document, location: { pathname }, window };
  window.window = window;
  vm.runInNewContext(source, sandbox, { filename: 'render-performance.js' });
  return { styles, listeners };
}

function makeDropdown() {
  return {
    attrs: {},
    contained: null,
    contains(node) { return node === this.contained; },
    setAttribute(name, value) { this.attrs[name] = String(value); },
    getAttribute(name) { return this.attrs[name] ?? null; },
  };
}

const rootStyles = run(rootSource, '/').styles;
assert.equal(rootStyles.length, 1, 'root hook must inject one stylesheet');
assert.equal(rootStyles[0].id, 'owui-android-render-performance');
const css = rootStyles[0].textContent;
assert.ok(css.includes('#message-input-container'));
assert.ok(css.includes('[data-composer-id]'));
assert.ok(css.includes('backdrop-filter:none !important'));
assert.ok(css.includes('-webkit-backdrop-filter:none !important'));
assert.ok(css.includes('[data-dropdown]'));
assert.ok(css.includes('will-change:transform,opacity'));
assert.ok(css.includes('data-owui-android-closing'));
assert.ok(css.includes('opacity:0 !important'));
assert.ok(css.includes('transition:transform 180ms'));

assert.equal(run(rootSource, '/').styles.length, 1, 'second run must not duplicate the stylesheet');
const skipped = run(subpathSource, '/');
assert.equal(skipped.styles.length, 0, 'subpath hook must not apply outside its base path');
const applied = run(subpathSource, '/owui/');
assert.equal(applied.styles.length, 1, 'subpath hook must apply under its base path');

const dropdown = makeDropdown();
const env = run(rootSource, '/', [dropdown]);
const clickListener = (env.listeners.click || []).find((l) => l.capture);
const keyListener = (env.listeners.keydown || []).find((l) => l.capture);
assert.ok(clickListener, 'capture click listener must be installed');
assert.ok(keyListener, 'capture keydown listener must be installed');

const inside = { nodeType: 1, closest() { return null; } };
dropdown.contained = inside;
clickListener.fn({ target: inside });
assert.equal(dropdown.getAttribute('data-owui-android-closing'), null, 'clicks inside the dropdown must not mark it closing');

const outside = { nodeType: 1, closest() { return null; } };
clickListener.fn({ target: outside });
assert.equal(dropdown.getAttribute('data-owui-android-closing'), 'true', 'outside click must mark the dropdown closing');

const second = makeDropdown();
const env2 = run(rootSource, '/', [second]);
const click2 = (env2.listeners.click || []).find((l) => l.capture);
const key2 = (env2.listeners.keydown || []).find((l) => l.capture);
const otherPortaled = { nodeType: 1, closest() { return { role: 'menu' }; } };
click2.fn({ target: otherPortaled });
assert.equal(second.getAttribute('data-owui-android-closing'), null, 'clicks inside another portaled menu must not mark closing');
key2.fn({ key: 'Escape' });
assert.equal(second.getAttribute('data-owui-android-closing'), 'true', 'Escape must mark the dropdown closing');

console.log('ALL OK');
