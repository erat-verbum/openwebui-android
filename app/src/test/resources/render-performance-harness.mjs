import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const [rootPath, subpathPath] = process.argv.slice(2);
const rootSource = fs.readFileSync(rootPath, 'utf8');
const subpathSource = fs.readFileSync(subpathPath, 'utf8');

function run(source, pathname) {
  const styles = [];
  const document = {
    documentElement: { appendChild(node) { styles.push(node); } },
    head: null,
    body: null,
    getElementById(id) { return styles.find((s) => s.id === id) || null; },
    createElement(tag) {
      assert.equal(tag, 'style');
      return { id: '', textContent: '' };
    },
    addEventListener() {},
  };
  const sandbox = { document, location: { pathname }, window: {} };
  sandbox.window = sandbox;
  vm.runInNewContext(source, sandbox, { filename: 'render-performance.js' });
  return styles;
}

const rootStyles = run(rootSource, '/');
assert.equal(rootStyles.length, 1, 'root hook must inject one stylesheet');
assert.equal(rootStyles[0].id, 'owui-android-render-performance');
const css = rootStyles[0].textContent;
assert.ok(css.includes('#message-input-container'));
assert.ok(css.includes('[data-composer-id]'));
assert.ok(css.includes('backdrop-filter:none !important'));
assert.ok(css.includes('-webkit-backdrop-filter:none !important'));
assert.ok(css.includes('[data-dropdown]'));
assert.ok(css.includes('will-change:transform,opacity'));

assert.equal(run(rootSource, '/').length, 1, 'second run must not duplicate the stylesheet');
const skipped = run(subpathSource, '/');
assert.equal(skipped.length, 0, 'subpath hook must not apply outside its base path');
const applied = run(subpathSource, '/owui/');
assert.equal(applied.length, 1, 'subpath hook must apply under its base path');

console.log('ALL OK');
