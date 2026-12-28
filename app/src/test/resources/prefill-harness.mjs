import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const [scriptPath, marker] = process.argv.slice(2);
const source = fs.readFileSync(scriptPath, 'utf8');
const sharedText = '> hello\n\n';
const firstLine = '> hello';
const origin = 'https://chat.example.com';

function runScenario({ withObserver, insertText = true }) {
  let now = 0;
  let nextTimerId = 1;
  const timers = [];
  const posts = [];
  const logs = [];
  const observers = [];

  function setTimeoutFn(fn, delay = 0) {
    const entry = { id: nextTimerId++, time: now + Math.max(0, Number(delay) || 0), fn, cancelled: false };
    timers.push(entry);
    return entry.id;
  }
  function clearTimeoutFn(id) {
    for (const entry of timers) {
      if (entry.id === id) entry.cancelled = true;
    }
  }
  function runTo(limit) {
    while (true) {
      let nextIndex = -1;
      for (let i = 0; i < timers.length; i++) {
        const entry = timers[i];
        if (entry.cancelled || entry.time > limit) continue;
        if (
          nextIndex < 0 ||
          entry.time < timers[nextIndex].time ||
          (entry.time === timers[nextIndex].time && entry.id < timers[nextIndex].id)
        ) {
          nextIndex = i;
        }
      }
      if (nextIndex < 0) break;
      const job = timers.splice(nextIndex, 1)[0];
      now = job.time;
      job.fn();
    }
    now = limit;
  }

  const input = {
    isContentEditable: true,
    textContent: '',
    focusCalls: 0,
    getAttribute(name) {
      return name === 'contenteditable' ? 'true' : null;
    },
    focus() {
      this.focusCalls++;
      document.activeElement = this;
    },
  };
  const selection = {
    ranges: [],
    removeAllRanges() {
      this.ranges = [];
    },
    addRange(range) {
      this.ranges.push(range);
    },
  };
  const document = {
    activeElement: null,
    getElementById(id) {
      return id === 'chat-input' ? input : null;
    },
    querySelectorAll() {
      return [];
    },
    createRange() {
      return {
        node: null,
        collapsedToEnd: false,
        selectNodeContents(node) {
          this.node = node;
        },
        collapse(toStart) {
          this.collapsedToEnd = !toStart;
        },
      };
    },
  };
  class FakeMutationObserver {
    constructor(callback) {
      this.callback = callback;
      this.disconnected = false;
      observers.push(this);
    }
    observe(target, options) {
      this.target = target;
      this.options = options;
    }
    disconnect() {
      this.disconnected = true;
    }
    trigger() {
      if (!this.disconnected) this.callback([]);
    }
  }
  const window = {
    location: { origin },
    postMessage(data, targetOrigin) {
      posts.push({ data, targetOrigin });
      if (!insertText) return;
      setTimeoutFn(() => {
        input.textContent = firstLine;
        for (const observer of observers) observer.trigger();
      }, 150);
    },
    getSelection() {
      return selection;
    },
  };
  const sandbox = {
    window,
    document,
    setTimeout: setTimeoutFn,
    clearTimeout: clearTimeoutFn,
    console: { log: (message) => logs.push(String(message)) },
    Date,
    MutationObserver: withObserver ? FakeMutationObserver : undefined,
  };
  sandbox.window.window = sandbox;

  vm.runInNewContext(source, sandbox, { filename: 'prefill-composer.js' });

  assert.equal(posts.length, 1, 'prefill must post exactly one input:prompt message');
  assert.equal(posts[0].data.type, 'input:prompt');
  assert.equal(posts[0].data.text, sharedText);
  assert.equal(posts[0].targetOrigin, origin);
  assert.ok(input.focusCalls >= 1, 'initial focus attempt should run');
  assert.equal(logs.length, 0, 'keyboard marker must wait until shared text is present');

  if (!insertText) {
    runTo(5000);
    assert.equal(logs.length, 0, 'keyboard marker must not fire when shared text never appears');
    assert.ok(posts.length > 1, 'prompt should be retried while the composer stays empty');
    if (withObserver) {
      runTo(16000);
      assert.equal(observers[0].disconnected, true, 'observer should stop at the deadline');
    }
    return;
  }

  runTo(149);
  assert.equal(logs.length, 0, 'keyboard marker must wait for async text insertion');
  assert.equal(selection.ranges.length, 1, 'initial focus should place a selection');
  assert.equal(selection.ranges[0].node, input);
  assert.equal(selection.ranges[0].collapsedToEnd, true);

  runTo(withObserver ? 150 : 300);
  assert.ok(
    input.focusCalls >= 2,
    'input should be focused after async text appears',
  );
  assert.equal(
    selection.ranges[selection.ranges.length - 1].node,
    input,
    'selection should be placed in the composer',
  );
  assert.equal(
    selection.ranges[selection.ranges.length - 1].collapsedToEnd,
    true,
    'cursor should be collapsed at the end of the composer',
  );
  assert.equal(logs.length, 0, 'marker is announced after the follow-up focus');

  runTo(withObserver ? 200 : 350);
  assert.equal(logs.filter((m) => m === marker).length, 1, 'focus marker must be logged once');
  assert.ok(
    input.focusCalls >= 3,
    'follow-up focus should run after the text is set',
  );
  if (withObserver) {
    assert.equal(observers.length, 1);
    assert.equal(observers[0].disconnected, true, 'observer should stop after focus');
  }

  runTo(5000);
  assert.equal(logs.filter((m) => m === marker).length, 1, 'marker must not repeat');
  assert.equal(posts.length, 1, 'prefill must not post again');
}

runScenario({ withObserver: true });
runScenario({ withObserver: false });
runScenario({ withObserver: true, insertText: false });
console.log('ALL OK');
