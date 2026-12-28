import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const [enableRootPath, enableSubpathPath, disablePath] = process.argv.slice(2);
const enableRoot = fs.readFileSync(enableRootPath, 'utf8');
const enableSubpath = fs.readFileSync(enableSubpathPath, 'utf8');
const disable = fs.readFileSync(disablePath, 'utf8');

let styles = [];
let nextId = 1;
const document = {
  head: {
    appendChild(node) {
      styles.push(node);
    },
  },
  createElement(tag) {
    assert.equal(tag, 'style');
    return { nodeType: 1, id: '', textContent: '', parentNode: null, _id: nextId++ };
  },
  getElementById(id) {
    return styles.find((style) => style.id === id) || null;
  },
  addEventListener() {},
};
for (const style of []) style.parentNode = null;
const originalAppend = document.head.appendChild;
document.head.appendChild = function (node) {
  node.parentNode = {
    removeChild(child) {
      styles = styles.filter((candidate) => candidate !== child);
    },
  };
  originalAppend.call(this, node);
};
const sandbox = {
  window: { location: { pathname: '/c/chat-1' } },
  document,
};
sandbox.window.window = sandbox.window;
sandbox.document = document;

// Subpath script must refuse to run on a page outside its base path.
document.head.appendChild = function (node) {
  throw new Error('style must not be added outside the base path: ' + node.id);
};
vm.runInNewContext(enableSubpath, sandbox, { filename: 'bold-subpath.js' });
assert.equal(styles.length, 0);

// Root script should add exactly one style element with the bold CSS.
document.head.appendChild = function (node) {
  node.parentNode = {
    removeChild(child) {
      styles = styles.filter((candidate) => candidate !== child);
    },
  };
  styles.push(node);
};
vm.runInNewContext(enableRoot, sandbox, { filename: 'bold-enable.js' });
assert.equal(styles.length, 1);
assert.equal(styles[0].id, 'owui-android-bold-text');
assert.ok(styles[0].textContent.includes('font-weight: 700 !important'));
assert.ok(styles[0].textContent.includes('html, body, body *'));

// Running it again must not duplicate the style.
vm.runInNewContext(enableRoot, sandbox, { filename: 'bold-enable-again.js' });
assert.equal(styles.length, 1);

// The disable script removes the existing style.
vm.runInNewContext(disable, sandbox, { filename: 'bold-disable.js' });
assert.equal(styles.length, 0);

console.log('ALL OK');
