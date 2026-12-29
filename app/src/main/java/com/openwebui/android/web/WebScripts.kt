package com.openwebui.android.web

import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

const val NATIVE_BRIDGE_NAME = "__owuiNative"

/**
 * JavaScript injected into the WebView. Every function returns a self-contained script that can be
 * injected with `WebViewCompat.addDocumentStartJavaScript` or `evaluateJavascript`.
 */
object WebScripts {
    internal const val PREFILL_FOCUSED_MARKER = "__owui_prefill_focused"

    private fun basePathGuardScript(basePath: String): String {
        val normalized = normalizeScriptBasePath(basePath)
        val literal = jsStringLiteral(normalized)
        return """
  var __OWUI_BASE_PATH = $literal;
  function __owuiIsUnderBasePath() {
    try {
      if (__OWUI_BASE_PATH === '/') return true;
      var base = __OWUI_BASE_PATH.charAt(__OWUI_BASE_PATH.length - 1) === '/'
        ? __OWUI_BASE_PATH
        : __OWUI_BASE_PATH + '/';
      var path = String(window.location.pathname || '');
      return path === base.slice(0, -1) || path.indexOf(base) === 0;
    } catch (e) {
      return false;
    }
  }
  if (!__owuiIsUnderBasePath()) return;
""".trimIndent()
    }

    internal fun normalizeScriptBasePath(basePath: String?): String {
        val trimmed = basePath?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        val withLeading = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        return if (withLeading.endsWith("/")) withLeading else "$withLeading/"
    }

    /**
     * Defines `window.tether` at document start, before Open WebUI's own scripts run (D4).
     *
     * Requests go through the WebKit `WebMessageListener` object injected as `window.__owuiNative`
     * via `postMessage`, and replies arrive on the object's `message` event. If the object is not
     * injected (old WebView without `WEB_MESSAGE_LISTENER`), no tether is installed so the page
     * falls back to its normal login instead of receiving a token bridge. On subpath deployments
     * the shim refuses to install outside [basePath].
     */
    fun tetherShim(basePath: String = "/"): String = """
(function () {
${basePathGuardScript(basePath)}
  if (window.__owuiTetherShimInstalled) return;
  if (window.tether && window.tether.version === 1) return;
  var native = window.__owuiNative;
  if (!native || typeof native.postMessage !== 'function') return;
  window.__owuiTetherShimInstalled = true;

  var tokenListeners = [];
  var eventListeners = [];
  var pending = {};
  var nextId = 1;
  var listenerInstalled = false;

  var REQUEST_TIMEOUT_MS = 20000;

  function handleReply(event) {
    try {
      var data = event && event.data;
      if (typeof data !== 'string') return;
      var reply = JSON.parse(data);
      if (!reply || typeof reply !== 'object') return;
      var id = reply.id;
      if (id === null || id === undefined) return;
      var entry = pending[id];
      if (!entry) return;
      delete pending[id];
      if (entry.timer !== null) clearTimeout(entry.timer);
      if (reply.ok === true) {
        entry.resolve(reply.result === undefined ? null : reply.result);
      } else {
        var message = typeof reply.error === 'string' && reply.error ? reply.error : 'unavailable';
        entry.reject(new Error(message));
      }
    } catch (e) {}
  }

  function installReplyListener() {
    if (listenerInstalled) return;
    listenerInstalled = true;
    try {
      if (typeof native.addEventListener === 'function') {
        native.addEventListener('message', handleReply);
      } else {
        native.onmessage = handleReply;
      }
    } catch (e) {}
  }

  function parseAccess(raw) {
    if (raw === null || raw === undefined) return null;
    if (typeof raw === 'object') {
      if (typeof raw.token !== 'string' || raw.token.length === 0) return null;
      return {
        token: raw.token,
        expiresAt: typeof raw.expiresAt === 'number' && isFinite(raw.expiresAt) ? raw.expiresAt : null
      };
    }
    if (typeof raw !== 'string') return null;
    var trimmed = raw.trim();
    if (!trimmed || trimmed === 'null') return null;
    if (trimmed.charAt(0) === '{') {
      try {
        return parseAccess(JSON.parse(trimmed));
      } catch (e) {
        return null;
      }
    }
    return { token: trimmed, expiresAt: null };
  }

  function request(method, args) {
    installReplyListener();
    return new Promise(function (resolve, reject) {
      var id = nextId++;
      var timer = null;
      try {
        timer = setTimeout(function () {
          if (!pending[id]) return;
          delete pending[id];
          reject(new Error('timeout'));
        }, REQUEST_TIMEOUT_MS);
      } catch (e) {
        timer = null;
      }
      pending[id] = { resolve: resolve, reject: reject, timer: timer };
      try {
        native.postMessage(JSON.stringify({ id: id, method: method, args: args || [] }));
      } catch (e) {
        delete pending[id];
        if (timer !== null) clearTimeout(timer);
        reject(new Error('unavailable'));
      }
    });
  }

  function fireAndForget(method, args) {
    try {
      native.postMessage(JSON.stringify({ method: method, args: args || [] }));
    } catch (e) {}
  }

  function subscribe(list, callback) {
    if (typeof callback !== 'function') return function () {};
    list.push(callback);
    var active = true;
    return function () {
      if (!active) return;
      active = false;
      var index = list.indexOf(callback);
      if (index >= 0) list.splice(index, 1);
    };
  }

  window.tether = {
    version: 1,
    isFocused: function () {
      return request('isForeground', []).then(function (result) {
        return result === true;
      }).catch(function () {
        try { return !!document.hasFocus(); } catch (e) { return false; }
      });
    },
    focus: function () {
      try { window.focus(); } catch (e) {}
      return Promise.resolve();
    },
    onEvent: function (callback) {
      return subscribe(eventListeners, callback);
    },
    signedIn: function (token) {
      return Promise.resolve(parseAccess(token));
    },
    refresh: function (force) {
      return request('refreshToken', [!!force]).then(function (result) {
        return parseAccess(result);
      });
    },
    signedOut: function () {
      fireAndForget('webSignedOut', []);
      return Promise.resolve();
    },
    onToken: function (callback) {
      return subscribe(tokenListeners, callback);
    }
  };

  window.__owuiDispatchToken = function (raw) {
    var access = parseAccess(raw);
    if (!access) return;
    var listeners = tokenListeners.slice();
    for (var i = 0; i < listeners.length; i++) {
      try {
        var result = listeners[i](access);
        if (result && typeof result.catch === 'function') result.catch(function () {});
      } catch (e) {}
    }
  };
})();
""".trimIndent()

    /**
     * Wraps `window.fetch` and history navigation to report chats whose reply has started to
     * native for reply notifications (D8). Only successful POST responses to
     * `/api/chat/completions` are considered; failed or aborted requests never track. The original
     * Response is returned unchanged and only a JSON clone (when content-type is JSON) is read.
     * For a new chat without a response chat id, a 60 second route watcher reports
     * `onReplyStarted(chatId, title)` once the URL changes to `/c/<chatId>`.
     */
    fun replyTrackingHook(basePath: String = "/"): String = """
(function () {
${basePathGuardScript(basePath)}
  if (window.__owuiReplyHookInstalled) return;
  window.__owuiReplyHookInstalled = true;

  var WATCH_LIMIT_MS = 60000;
  var NEW_CHAT_PATH = /(?:^|\/)c\/([^\/?#]+)\/?${'$'}/;

  var armed = false;
  var armedPath = '';
  var armedAt = 0;
  var watchTimer = null;
  var watchExpiry = null;
  var lastReportedChatId = '';

  function callNative(method, args) {
    try {
      var native = window.__owuiNative;
      if (native && typeof native.postMessage === 'function') {
        native.postMessage(JSON.stringify({ method: method, args: args || [] }));
      }
    } catch (e) {}
  }

  function chatIdFromPath(pathname) {
    try {
      var match = NEW_CHAT_PATH.exec(String(pathname || ''));
      if (!match) return '';
      var id = decodeURIComponent(match[1]);
      return id && id !== 'new' ? id : '';
    } catch (e) {
      return '';
    }
  }

  function stopTimer() {
    try {
      if (watchTimer !== null) clearInterval(watchTimer);
    } catch (e) {}
    watchTimer = null;
    try {
      if (watchExpiry !== null) clearTimeout(watchExpiry);
    } catch (e) {}
    watchExpiry = null;
  }

  function disarm() {
    armed = false;
    stopTimer();
  }

  function reportChatRoute() {
    try {
      var id = chatIdFromPath(window.location.pathname);
      if (!id || id === lastReportedChatId) return;
      lastReportedChatId = id;
      callNative('onChatOpened', [id]);
    } catch (e) {}
  }

  function notifyRoute() {
    if (!armed) return false;
    try {
      if (Date.now() - armedAt > WATCH_LIMIT_MS) {
        disarm();
        return false;
      }
      var id = chatIdFromPath(window.location.pathname);
      if (!id) return false;
      var baseId = chatIdFromPath(armedPath);
      if (baseId && baseId === id) {
        disarm();
        return false;
      }
      disarm();
      callNative('onReplyStarted', [id, String(document.title || '')]);
      return true;
    } catch (e) {
      return false;
    }
  }

  function armNewChatWatcher() {
    stopTimer();
    armed = true;
    armedPath = window.location.pathname;
    armedAt = Date.now();
    try {
      watchTimer = setInterval(function () {
        if (!armed) { stopTimer(); return; }
        if (Date.now() - armedAt > WATCH_LIMIT_MS) { disarm(); return; }
        notifyRoute();
      }, 1000);
      watchExpiry = setTimeout(function () {
        disarm();
      }, WATCH_LIMIT_MS);
    } catch (e) {
      disarm();
    }
  }

  try {
    var originalPushState = history.pushState;
    if (typeof originalPushState === 'function') {
      history.pushState = function () {
        var result = originalPushState.apply(this, arguments);
        try { notifyRoute(); } catch (e) {}
        try { reportChatRoute(); } catch (e) {}
        return result;
      };
    }
    var originalReplaceState = history.replaceState;
    if (typeof originalReplaceState === 'function') {
      history.replaceState = function () {
        var result = originalReplaceState.apply(this, arguments);
        try { notifyRoute(); } catch (e) {}
        try { reportChatRoute(); } catch (e) {}
        return result;
      };
    }
    window.addEventListener('popstate', function () {
      try { notifyRoute(); } catch (e) {}
      try { reportChatRoute(); } catch (e) {}
    });
    window.addEventListener('hashchange', function () {
      try { notifyRoute(); } catch (e) {}
      try { reportChatRoute(); } catch (e) {}
    });
  } catch (e) {}

  function resolveUrl(input) {
    try {
      var raw = typeof input === 'string'
        ? input
        : (input && typeof input.url === 'string' ? input.url : String(input));
      return new URL(raw, window.location.href);
    } catch (e) {
      return null;
    }
  }

  function isChatCompletionPost(input, init) {
    var url = resolveUrl(input);
    if (!url || !url.pathname.endsWith('/api/chat/completions')) return false;
    var method = (init && init.method)
      ? init.method
      : (input && typeof input === 'object' && input.method ? input.method : 'GET');
    return String(method).toUpperCase() === 'POST';
  }

  function readRequestBody(input, init) {
    try {
      if (init && init.body !== undefined && init.body !== null) {
        if (typeof init.body === 'string') return Promise.resolve(init.body);
        if (typeof init.body.text === 'function') return Promise.resolve(init.body.text());
        if (typeof URLSearchParams !== 'undefined' && init.body instanceof URLSearchParams) {
          return Promise.resolve(init.body.toString());
        }
        return Promise.resolve(String(init.body));
      }
      if (input && typeof input === 'object' && typeof input.clone === 'function') {
        return input.clone().text();
      }
    } catch (e) {}
    return Promise.resolve(null);
  }

  function parseRequestInfo(text) {
    try {
      if (typeof text !== 'string' || !text) return null;
      var body = JSON.parse(text);
      if (!body || typeof body !== 'object') return null;
      var chatId = typeof body.chat_id === 'string' ? body.chat_id.trim() : '';
      var isNewChat = !chatId && (body.parent_id === null || body.parent_id === undefined);
      return { chatId: chatId, isNewChat: isNewChat };
    } catch (e) {
      return null;
    }
  }

  function readResponseChatId(res) {
    try {
      var headers = res && res.headers;
      if (headers && typeof headers.get === 'function') {
        var headerId = headers.get('x-chat-id');
        if (typeof headerId === 'string' && headerId.trim()) {
          return Promise.resolve(headerId.trim());
        }
        var contentType = headers.get('content-type') || '';
        if (String(contentType).toLowerCase().indexOf('json') < 0) {
          return Promise.resolve('');
        }
      }
      if (!res || typeof res.clone !== 'function') return Promise.resolve('');
      var clone = res.clone();
      if (!clone || typeof clone.json !== 'function') return Promise.resolve('');
      return clone.json().then(function (data) {
        return data && typeof data === 'object' && typeof data.chat_id === 'string'
          ? data.chat_id.trim()
          : '';
      }).catch(function () { return ''; });
    } catch (e) {
      return Promise.resolve('');
    }
  }

  function handleChatResponse(res, bodyPromise) {
    try {
      if (!res || !res.ok) return;
      var requestInfoPromise = Promise.resolve(bodyPromise)
        .then(parseRequestInfo)
        .catch(function () { return null; });
      var responseChatIdPromise = readResponseChatId(res);
      Promise.all([requestInfoPromise, responseChatIdPromise]).then(function (values) {
        try {
          var req = values[0];
          var responseChatId = values[1];
          var chatId = responseChatId || (req && req.chatId) || '';
          if (chatId) {
            callNative('onReplyStarted', [chatId, String(document.title || '')]);
            return;
          }
          if (req && req.isNewChat) {
            armNewChatWatcher();
          }
        } catch (e) {}
      }).catch(function () {});
    } catch (e) {}
  }

  try {
    var originalFetch = window.fetch;
    if (typeof originalFetch === 'function') {
      window.fetch = function (input, init) {
        var chatRequest = false;
        var bodyPromise = null;
        try {
          if (isChatCompletionPost(input, init)) {
            chatRequest = true;
            bodyPromise = readRequestBody(input, init);
          }
        } catch (e) {}
        var promise = originalFetch.apply(this, arguments);
        if (!chatRequest) return promise;
        return promise.then(function (res) {
          try { handleChatResponse(res, bodyPromise); } catch (e) {}
          return res;
        }, function (err) {
          throw err;
        });
      };
    }
  } catch (e) {}

  window.__owuiNotifyRoute = function () {
    try { return notifyRoute(); } catch (e) { return false; }
  };
  reportChatRoute();
})();
""".trimIndent()

    /**
     * Intercepts `blob:`/`data:` downloads triggered by `<a download>` clicks (including
     * FileSaver-style programmatic clicks and detached anchors) and forwards the bytes to native
     * `saveDownload`. Ordinary links and non-object URLs are left untouched.
     */
    fun downloadHook(basePath: String = "/"): String = """
(function () {
${basePathGuardScript(basePath)}
  if (window.__owuiDownloadHookInstalled) return;
  window.__owuiDownloadHookInstalled = true;

  var MAX_DOWNLOAD_BYTES = 52428800;
  var objectBlobs = {};

  function callNative(method, args) {
    try {
      var native = window.__owuiNative;
      if (native && typeof native.postMessage === 'function') {
        native.postMessage(JSON.stringify({ method: method, args: args || [] }));
      }
    } catch (e) {}
  }

  function isObjectUrl(href) {
    return typeof href === 'string' &&
      (href.indexOf('blob:') === 0 || href.indexOf('data:') === 0);
  }

  function sanitizeFilename(raw) {
    var name = String(raw === null || raw === undefined ? '' : raw).trim();
    try { name = decodeURIComponent(name); } catch (e) {}
    name = name.replace(/^.*[\\\/]/, '');
    name = name.replace(/[\u0000-\u001f\u007f<>:"|?*]/g, '_');
    name = name.trim();
    while (name.length > 0 && (name.charAt(name.length - 1) === '.' || name.charAt(name.length - 1) === ' ')) {
      name = name.slice(0, -1);
    }
    if (!name || name === '.' || name === '..') name = 'download';
    if (name.length > 128) name = name.slice(0, 128);
    return name;
  }

  function toBase64(buffer) {
    var bytes = new Uint8Array(buffer);
    var binary = '';
    var chunk = 0x8000;
    for (var i = 0; i < bytes.length; i += chunk) {
      var end = Math.min(bytes.length, i + chunk);
      var part = '';
      for (var j = i; j < end; j++) part += String.fromCharCode(bytes[j]);
      binary += part;
    }
    return btoa(binary);
  }

  function sendBlob(blob, filename) {
    try {
      if (!blob) return;
      if (typeof blob.size === 'number' && blob.size > MAX_DOWNLOAD_BYTES) return;
      var mime = typeof blob.type === 'string' && blob.type
        ? blob.type
        : 'application/octet-stream';
      var onBuffer = function (buffer) {
        try {
          callNative('saveDownload', [sanitizeFilename(filename), mime, toBase64(buffer)]);
        } catch (e) {}
      };
      if (typeof blob.arrayBuffer === 'function') {
        blob.arrayBuffer().then(onBuffer).catch(function () {});
        return;
      }
      var reader = new FileReader();
      reader.onload = function () { onBuffer(reader.result); };
      reader.onerror = function () {};
      reader.readAsArrayBuffer(blob);
    } catch (e) {}
  }

  function readDataUrl(href, filename) {
    try {
      var comma = href.indexOf(',');
      if (comma < 0) return;
      var meta = href.slice(5, comma);
      var isBase64 = /;base64/i.test(meta);
      var payload = href.slice(comma + 1);
      var bytes;
      if (isBase64) {
        var raw = atob(payload);
        bytes = new Uint8Array(raw.length);
        for (var i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i) & 0xff;
      } else {
        var text = decodeURIComponent(payload);
        if (typeof TextEncoder !== 'undefined') {
          bytes = new TextEncoder().encode(text);
        } else {
          bytes = new Uint8Array(text.length);
          for (var j = 0; j < text.length; j++) bytes[j] = text.charCodeAt(j) & 0xff;
        }
      }
      var mime = meta.split(';')[0] || 'text/plain';
      sendBlob(new Blob([bytes], { type: mime }), filename);
    } catch (e) {}
  }

  function readBlobUrl(href, filename) {
    var stored = objectBlobs[href];
    if (stored) {
      sendBlob(stored, filename);
      return;
    }
    if (href.indexOf('data:') === 0) {
      readDataUrl(href, filename);
      return;
    }
    try {
      fetch(href).then(function (res) { return res.blob(); }).then(function (blob) {
        sendBlob(blob, filename);
      }).catch(function () {});
    } catch (e) {}
  }

  function anchorDownloadInfo(anchor) {
    try {
      if (!anchor || String(anchor.tagName || '').toUpperCase() !== 'A') return null;
      if (typeof anchor.hasAttribute === 'function' && !anchor.hasAttribute('download')) {
        return null;
      }
      var rawHref = typeof anchor.getAttribute === 'function' ? anchor.getAttribute('href') : '';
      var href = anchor.href || rawHref || '';
      if (!isObjectUrl(href)) return null;
      var name = '';
      if (typeof anchor.getAttribute === 'function') {
        name = anchor.getAttribute('download') || '';
      }
      if (!name && typeof anchor.download === 'string') name = anchor.download;
      if (!name) name = 'download';
      return { href: href, filename: name };
    } catch (e) {
      return null;
    }
  }

  function handleAnchor(anchor, event) {
    var info = anchorDownloadInfo(anchor);
    if (!info) return false;
    if (event) {
      try { event.preventDefault(); } catch (e) {}
      try { event.stopPropagation(); } catch (e) {}
      try {
        if (typeof event.stopImmediatePropagation === 'function') event.stopImmediatePropagation();
      } catch (e) {}
    }
    readBlobUrl(info.href, info.filename);
    return true;
  }

  try {
    if (window.URL && typeof URL.createObjectURL === 'function') {
      var originalCreate = URL.createObjectURL.bind(URL);
      var originalRevoke = typeof URL.revokeObjectURL === 'function'
        ? URL.revokeObjectURL.bind(URL)
        : null;
      URL.createObjectURL = function (obj) {
        var url = originalCreate(obj);
        try {
          if (obj && typeof Blob !== 'undefined' && obj instanceof Blob) {
            objectBlobs[url] = obj;
            setTimeout(function () { delete objectBlobs[url]; }, 60000);
          }
        } catch (e) {}
        return url;
      };
      if (originalRevoke) {
        URL.revokeObjectURL = function (url) {
          try { originalRevoke(url); } catch (e) {}
          try { delete objectBlobs[url]; } catch (e) {}
        };
      }
    }
  } catch (e) {}

  try {
    document.addEventListener('click', function (event) {
      try {
        var node = event && event.target;
        var anchor = null;
        while (node && node !== document) {
          if (String(node.tagName || '').toUpperCase() === 'A') {
            anchor = node;
            break;
          }
          node = node.parentNode;
        }
        if (anchor && anchorDownloadInfo(anchor)) handleAnchor(anchor, event);
      } catch (e) {}
    }, true);
  } catch (e) {}

  try {
    var proto = window.HTMLAnchorElement ? HTMLAnchorElement.prototype : null;
    if (proto && typeof proto.click === 'function') {
      var originalClick = proto.click;
      proto.click = function () {
        try { if (handleAnchor(this, null)) return; } catch (e) {}
        return originalClick.apply(this, arguments);
      };
    }
    if (proto && typeof proto.dispatchEvent === 'function') {
      var originalDispatch = proto.dispatchEvent;
      proto.dispatchEvent = function (event) {
        try {
          if (event && String(event.type || '').toLowerCase() === 'click' &&
              handleAnchor(this, event)) {
            return false;
          }
        } catch (e) {}
        return originalDispatch.apply(this, arguments);
      };
    }
  } catch (e) {}
})();
""".trimIndent()

    /**
     * Adds an "Android App Settings" item directly above Open WebUI's Settings item in the
     * sidebar profile menu. The item is cloned from the real Settings button so the theme,
     * layout and hover styles match; clicking it uses the internal settings deep link
     * (`openwebui-android://settings`), which works with or without the Tether bridge.
     */
    fun appSettingsMenuHook(basePath: String = "/"): String = """
(function () {
${basePathGuardScript(basePath)}
  if (window.__owuiAndroidSettingsMenuInstalled) return;
  window.__owuiAndroidSettingsMenuInstalled = true;

  var ITEM_ATTR = 'data-owui-android-app-settings';
  var ITEM_LABEL = 'Android App Settings';
  var SETTINGS_URL = 'openwebui-android://settings';
  var RETRY_DELAYS = [0, 75, 200];
  var scheduled = false;

  function isSettingsButton(button) {
    try {
      if (!button || button.tagName !== 'BUTTON') return false;
      if (button.getAttribute('role') !== 'menuitem') return false;
      if (button.getAttribute(ITEM_ATTR) === 'true') return false;
      var label = button.querySelector('div.truncate');
      var text = label ? (label.textContent || '') : (button.textContent || '');
      return text.trim().toLowerCase() === 'settings';
    } catch (e) {
      return false;
    }
  }

  function findSettingsButton() {
    var buttons = document.querySelectorAll('.app-dropdown-menu button[role="menuitem"]');
    for (var i = 0; i < buttons.length; i++) {
      if (isSettingsButton(buttons[i])) return buttons[i];
    }
    return null;
  }

  function isProfileMenuTrigger(event) {
    try {
      var target = event && event.target;
      if (target && target.nodeType === 3) target = target.parentNode;
      var button = target && target.closest ? target.closest('button') : null;
      if (!button || !button.querySelectorAll) return false;
      var images = button.querySelectorAll('img');
      for (var i = 0; i < images.length; i++) {
        var src = String(images[i].getAttribute('src') || '');
        if (src.indexOf('/profile/image') !== -1) return true;
      }
      return false;
    } catch (e) {
      return false;
    }
  }

  function openAppSettings(event) {
    try {
      if (event) {
        event.preventDefault();
        event.stopPropagation();
      }
    } catch (e) {}
    try {
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }));
    } catch (e) {}
    try {
      window.location.href = SETTINGS_URL;
    } catch (e) {}
  }

  function buildItem(settingsButton) {
    var item = settingsButton.cloneNode(true);
    item.id = 'owui-android-app-settings';
    item.setAttribute(ITEM_ATTR, 'true');
    item.setAttribute('type', 'button');
    item.removeAttribute('aria-expanded');
    item.removeAttribute('aria-haspopup');
    item.removeAttribute('data-dropdown');

    var icon = item.firstElementChild;
    if (icon) {
      icon.innerHTML = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" class="size-3.5"><rect width="14" height="20" x="5" y="2" rx="2"/><path d="M12 18h.01"/></svg>';
    }
    var label = item.querySelector('div.truncate');
    if (label) {
      label.textContent = ITEM_LABEL;
    } else {
      item.textContent = ITEM_LABEL;
    }
    var children = Array.prototype.slice.call(item.children);
    for (var i = 0; i < children.length; i++) {
      if (children[i] !== icon && children[i] !== label) {
        try { item.removeChild(children[i]); } catch (e) {}
      }
    }
    item.addEventListener('click', openAppSettings);
    return item;
  }

  function ensureMenuItem() {
    try {
      var existing = document.querySelectorAll('[' + ITEM_ATTR + '="true"]');
      for (var i = 0; i < existing.length; i++) {
        var current = existing[i];
        if (!isSettingsButton(current.nextElementSibling)) {
          try { current.parentNode.removeChild(current); } catch (e) {}
        }
      }
      var target = findSettingsButton();
      if (!target || !target.parentNode) return false;
      var previous = target.previousElementSibling;
      if (previous && previous.getAttribute(ITEM_ATTR) === 'true') return true;
      target.parentNode.insertBefore(buildItem(target), target);
      return true;
    } catch (e) {
      return false;
    }
  }

  function scheduleEnsure() {
    if (scheduled) return;
    scheduled = true;
    var attempt = 0;
    function run() {
      if (ensureMenuItem()) {
        scheduled = false;
        return;
      }
      attempt++;
      if (attempt < RETRY_DELAYS.length) {
        try {
          setTimeout(run, RETRY_DELAYS[attempt]);
          return;
        } catch (e) {}
      }
      scheduled = false;
    }
    try {
      setTimeout(run, 0);
    } catch (e) {
      scheduled = false;
      ensureMenuItem();
    }
  }

  try {
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', ensureMenuItem, { once: true });
    } else {
      ensureMenuItem();
    }
    document.addEventListener('click', function (event) {
      if (isProfileMenuTrigger(event)) scheduleEnsure();
    }, true);
    document.addEventListener('keydown', function (event) {
      if (!event) return;
      var key = event.key;
      if (key !== 'Enter' && key !== ' ' && key !== 'ArrowDown') return;
      if (isProfileMenuTrigger(event) ||
          isProfileMenuTrigger({ target: document.activeElement })) {
        scheduleEnsure();
      }
    }, true);
  } catch (e) {
    try { ensureMenuItem(); } catch (e2) {}
  }
})();
""".trimIndent()

    /**
     * Suppresses Open WebUI's own in-page `NotificationToast` cards while the native bridge is
     * active: reply notifications are handled by Android when the app is in the background, and
     * showing Open WebUI's card while the app is in the foreground is a duplicate (R13).
     */
    fun notificationToastSuppressionHook(basePath: String = "/"): String = """
(function () {
${basePathGuardScript(basePath)}
  if (window.__owuiNotificationToastSuppressionInstalled) return;
  window.__owuiNotificationToastSuppressionInstalled = true;

  var STYLE_ID = 'owui-android-suppress-toasts';
  var TOAST_SELECTOR = '[data-toast-custom]';
  var TOASTER_SELECTOR = '[data-sonner-toaster]';
  var toasterObserver = null;
  var bodyObserver = null;

  function ensureStyle() {
    try {
      if (document.getElementById(STYLE_ID)) return;
      var style = document.createElement('style');
      style.id = STYLE_ID;
      style.textContent = TOAST_SELECTOR + '{display:none !important;}' +
        '[data-sonner-toast]:has(' + TOAST_SELECTOR + '){display:none !important;}';
      var parent = document.head || document.documentElement || document.body;
      if (parent) parent.appendChild(style);
      else document.addEventListener('DOMContentLoaded', ensureStyle, { once: true });
    } catch (e) {}
  }

  function dismissToast(toast) {
    if (!toast) return;
    try { if (toast.style) toast.style.display = 'none'; } catch (e) {}
    try {
      var button = toast.querySelector('button[aria-label]');
      if (button) {
        button.click();
        return;
      }
      var outer = toast.closest ? toast.closest('[data-sonner-toast]') : null;
      var target = outer || toast;
      if (target.parentNode) target.parentNode.removeChild(target);
    } catch (e) {}
  }

  function dismissInside(root) {
    try {
      var toasts = root.querySelectorAll ? root.querySelectorAll(TOAST_SELECTOR) : [];
      for (var i = toasts.length - 1; i >= 0; i--) dismissToast(toasts[i]);
    } catch (e) {}
  }

  function findToaster() {
    try { return document.querySelector(TOASTER_SELECTOR); } catch (e) { return null; }
  }

  function attachToaster(toaster) {
    try {
      if (toasterObserver) toasterObserver.disconnect();
      toasterObserver = new MutationObserver(function (records) {
        try {
          for (var r = 0; r < records.length; r++) {
            var added = records[r].addedNodes || [];
            for (var i = 0; i < added.length; i++) {
              var node = added[i];
              if (!node || node.nodeType !== 1) continue;
              if (node.matches && node.matches(TOAST_SELECTOR)) {
                dismissToast(node);
              } else if (node.querySelector) {
                var toast = node.querySelector(TOAST_SELECTOR);
                if (toast) dismissToast(toast);
              }
            }
          }
        } catch (e) {}
      });
      toasterObserver.observe(toaster, { childList: true });
      dismissInside(toaster);
      return true;
    } catch (e) {
      return false;
    }
  }

  function start() {
    ensureStyle();
    if (!document.body || typeof MutationObserver !== 'function') return;
    var existing = findToaster();
    if (existing && attachToaster(existing)) return;
    try {
      bodyObserver = new MutationObserver(function () {
        var toaster = findToaster();
        if (toaster && attachToaster(toaster)) {
          try { bodyObserver.disconnect(); } catch (e) {}
          bodyObserver = null;
        }
      });
      bodyObserver.observe(document.body, { childList: true });
    } catch (e) {}
  }

  if (document.body) start();
  else document.addEventListener('DOMContentLoaded', start, { once: true });
})();
""".trimIndent()

    /**
     * Small render-performance stylesheet and event hook for WebView. Disables the composer's
     * translucent backdrop blur (which forces an extra full-screen blur render pass on every
     * compositor frame), promotes the profile dropdown to its own layer, and turns its dismissal
     * into a compositor CSS transition (Svelte's default JS-driven outro can look like an
     * instant pop under WebView's synchronous compositor). No DOM observers are used.
     */
    fun renderPerformanceStyleHook(basePath: String = "/"): String = """
(function () {
${basePathGuardScript(basePath)}
  if (window.__owuiRenderPerformanceStyleInstalled) return;
  window.__owuiRenderPerformanceStyleInstalled = true;
  var STYLE_ID = 'owui-android-render-performance';
  var CLOSING_ATTR = 'data-owui-android-closing';
  function apply() {
    try {
      if (document.getElementById(STYLE_ID)) return;
      var style = document.createElement('style');
      style.id = STYLE_ID;
      style.textContent =
        '#message-input-container,[data-composer-id]{backdrop-filter:none !important;-webkit-backdrop-filter:none !important;}' +
        '[data-dropdown]{will-change:transform,opacity;}' +
        '[data-dropdown][' + CLOSING_ATTR + ']{' +
          'opacity:0 !important;' +
          'transform:translate3d(0,-8px,0) scale(0.95) !important;' +
          'transition:transform 180ms cubic-bezier(0.33,1,0.68,1),opacity 180ms cubic-bezier(0.33,1,0.68,1) !important;' +
          'pointer-events:none !important;' +
        '}';
      var parent = document.head || document.documentElement || document.body;
      if (parent) parent.appendChild(style);
      else document.addEventListener('DOMContentLoaded', apply, { once: true });
    } catch (e) {}
  }
  function markDropdownsClosing(event) {
    try {
      var target = event && event.target;
      if (target && target.nodeType === 3) target = target.parentNode;
      if (!target) return;
      var dropdowns = document.querySelectorAll('[data-dropdown]');
      if (!dropdowns || !dropdowns.length) return;
      for (var i = 0; i < dropdowns.length; i++) {
        if (dropdowns[i].contains && dropdowns[i].contains(target)) return;
      }
      if (target.closest) {
        var portaled = target.closest('[role="menu"], [role="listbox"], [aria-modal="true"], [data-dropdown]');
        if (portaled) return;
      }
      for (var j = 0; j < dropdowns.length; j++) {
        try { dropdowns[j].setAttribute(CLOSING_ATTR, 'true'); } catch (e) {}
      }
    } catch (e) {}
  }
  function markAllDropdownsClosing() {
    try {
      var dropdowns = document.querySelectorAll('[data-dropdown]');
      for (var i = 0; i < dropdowns.length; i++) {
        try { dropdowns[i].setAttribute(CLOSING_ATTR, 'true'); } catch (e) {}
      }
    } catch (e) {}
  }
  try {
    if (typeof Element !== 'undefined' && Element.prototype &&
        typeof Element.prototype.animate === 'function') {
      var originalAnimate = Element.prototype.animate;
      Element.prototype.animate = function (keyframes, options) {
        try {
          if (this && this.nodeType === 1 && this.hasAttribute &&
              this.hasAttribute(CLOSING_ATTR)) {
            var duration = options && typeof options.duration === 'number' ? options.duration : 0;
            var dummy = document.createElement('div');
            var animation = originalAnimate.call(
              dummy, [{ opacity: '1' }], { duration: duration, fill: 'forwards' });
            try {
              animation.addEventListener('finish', function () {
                try { dummy.remove(); } catch (e) {}
              });
            } catch (e) {}
            return animation;
          }
        } catch (e) {}
        return originalAnimate.apply(this, arguments);
      };
    }
    window.addEventListener('click', markDropdownsClosing, true);
    window.addEventListener('keydown', function (event) {
      if (event && event.key === 'Escape') markAllDropdownsClosing();
    }, true);
  } catch (e) {}
  apply();
})();
""".trimIndent()

    fun boldTextStyleScript(basePath: String = "/", enabled: Boolean = true): String {
        val enabledLiteral = if (enabled) "true" else "false"
        return """
(function () {
${basePathGuardScript(basePath)}
  var STYLE_ID = 'owui-android-bold-text';
  function removeStyle() {
    try {
      var existing = document.getElementById(STYLE_ID);
      if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
    } catch (e) {}
  }
  if (!$enabledLiteral) {
    removeStyle();
    return;
  }
  function apply() {
    try {
      if (document.getElementById(STYLE_ID)) return;
      var style = document.createElement('style');
      style.id = STYLE_ID;
      style.textContent = 'html, body, body * { font-weight: 700 !important; }';
      var parent = document.head || document.documentElement || document.body;
      if (!parent) {
        document.addEventListener('DOMContentLoaded', apply, { once: true });
        return;
      }
      parent.appendChild(style);
    } catch (e) {}
  }
  apply();
})();
""".trimIndent()
    }

    /**
     * Scripts that must run before page scripts. The native bridge hooks are included only when
     * the Tether bridge is active; the Android settings menu item and bold-text style are
     * installed in both native and web-only modes.
     */
    fun documentStartScript(
        basePath: String = "/",
        includeNativeBridgeScripts: Boolean = true,
        boldText: Boolean = false,
    ): String = buildList {
        if (boldText) add(boldTextStyleScript(basePath, enabled = true))
        if (includeNativeBridgeScripts) {
            add(tetherShim(basePath))
            add(replyTrackingHook(basePath))
            add(downloadHook(basePath))
            add(notificationToastSuppressionHook(basePath))
        }
        add(appSettingsMenuHook(basePath))
        add(renderPerformanceStyleHook(basePath))
    }.joinToString("\n")

    /**
     * Prefills the Open WebUI composer through its same-origin `input:prompt` message (D7).
     * Retries for up to ~15 seconds while the chat input is not mounted yet, then focuses the
     * message input and places the cursor at the end.
     */
    fun prefillComposerScript(text: String): String {
        val literal = jsStringLiteral(text)
        return """
(function () {
  var text = $literal;
  var firstLine = text.split('\n')[0];
  var deadline = Date.now() + 15000;
  var observer = null;
  var finished = false;
  function findInput() {
    var input = document.getElementById('chat-input');
    if (input) return input;
    try {
      var candidates = document.querySelectorAll('textarea, [contenteditable="true"]');
      if (candidates && candidates.length > 0) return candidates[candidates.length - 1];
    } catch (e) {}
    return null;
  }
  function focusInput(input) {
    if (!input) return false;
    try {
      input.focus();
      if (typeof input.setSelectionRange === 'function') {
        var length = typeof input.value === 'string' ? input.value.length : 0;
        input.setSelectionRange(length, length);
      } else if (input.isContentEditable || input.getAttribute('contenteditable') === 'true') {
        var range = document.createRange();
        range.selectNodeContents(input);
        range.collapse(false);
        var selection = window.getSelection();
        if (selection) {
          selection.removeAllRanges();
          selection.addRange(range);
        }
      }
      return true;
    } catch (e) {
      return false;
    }
  }
  function hasSharedText(input) {
    var raw = typeof input.value === 'string' ? input.value : (input.textContent || '');
    return raw.indexOf(firstLine) !== -1;
  }
  function stopWatching() {
    finished = true;
    if (observer) {
      try { observer.disconnect(); } catch (e) {}
      observer = null;
    }
  }
  function announceFocused() {
    try { console.log('$PREFILL_FOCUSED_MARKER'); } catch (e) {}
  }
  function focusWhenReady() {
    if (finished) return;
    var input = findInput();
    if (!input || !hasSharedText(input)) return;
    if (!focusInput(input)) return;
    setTimeout(function () {
      focusInput(findInput());
      announceFocused();
    }, 50);
    stopWatching();
  }
  function watchInput(input) {
    if (observer || typeof MutationObserver !== 'function') return;
    try {
      observer = new MutationObserver(function () { focusWhenReady(); });
      observer.observe(input, { childList: true, subtree: true, characterData: true });
    } catch (e) {}
  }
  function postPrompt() {
    try {
      window.postMessage({ type: 'input:prompt', text: text }, window.location.origin);
    } catch (e) {}
  }
  function scheduleFocusRetries() {
    var delays = [100, 300, 600, 1000, 2000, 4000, 8000, 12000];
    for (var i = 0; i < delays.length; i++) {
      (function (delay) {
        setTimeout(function () {
          if (finished) return;
          if (Date.now() >= deadline) {
            stopWatching();
            return;
          }
          focusWhenReady();
        }, delay);
      })(delays[i]);
    }
    function retryIfEmpty() {
      if (finished) return;
      if (Date.now() >= deadline) {
        stopWatching();
        return;
      }
      var input = findInput();
      var raw = input ? (typeof input.value === 'string' ? input.value : (input.textContent || '')) : '';
      if (input && raw.trim().length === 0) postPrompt();
      setTimeout(retryIfEmpty, 1500);
    }
    setTimeout(retryIfEmpty, 1500);
    setTimeout(function () { stopWatching(); }, Math.max(0, deadline - Date.now()));
  }
  function attempt() {
    var input = findInput();
    if (input) {
      postPrompt();
      focusInput(input);
      watchInput(input);
      scheduleFocusRetries();
      return;
    }
    if (Date.now() < deadline) setTimeout(attempt, 250);
  }
  attempt();
})();
""".trimIndent()
    }

    /**
     * Dismisses Open WebUI's own in-page `NotificationToast` cards (the duplicate reply cards
     * shown for completed chats) and watches briefly for delayed ones after resuming from the
     * Android notification. Other sonner toasts are left alone.
     */
    fun dismissNotificationToastsScript(): String = """
(function () {
  var until = Date.now() + 10000;
  var scheduled = false;
  var observer = null;
  function stop() {
    if (observer) {
      try { observer.disconnect(); } catch (e) {}
      observer = null;
    }
  }
  function dismiss() {
    try {
      var toasts = document.querySelectorAll('[data-toast-custom]');
      for (var i = 0; i < toasts.length; i++) {
        var toast = toasts[i];
        var button = toast.querySelector('button[aria-label]');
        if (button) {
          try { button.click(); continue; } catch (e) {}
        }
        var outer = toast.closest ? toast.closest('[data-sonner-toast]') : null;
        var target = outer || toast;
        if (target.parentNode) target.parentNode.removeChild(target);
      }
    } catch (e) {}
  }
  function scheduleDismiss() {
    if (scheduled) return;
    scheduled = true;
    setTimeout(function () {
      scheduled = false;
      if (Date.now() <= until) dismiss();
      else stop();
    }, 50);
  }
  function start() {
    dismiss();
    if (typeof MutationObserver !== 'function' || !document.body) return;
    try {
      observer = new MutationObserver(function () {
        if (Date.now() > until) { stop(); return; }
        scheduleDismiss();
      });
      observer.observe(document.body, { childList: true, subtree: true });
    } catch (e) { observer = null; }
    setTimeout(function () { stop(); dismiss(); }, 10000);
  }
  if (document.body) start();
  else document.addEventListener('DOMContentLoaded', start, { once: true });
})();
""".trimIndent()

    /**
     * Client-side navigation when the Open WebUI SPA is already loaded: clicking a temporary
     * same-origin anchor lets SvelteKit's router change routes without reloading the WebView
     * (falling back to a normal location change if the click cannot be dispatched). Also
     * dismisses duplicate in-page reply notification toasts.
     */
    fun navigateToUrlScript(url: String): String {
        val literal = jsStringLiteral(url)
        val navigate = """
(function () {
  var url = $literal;
  try {
    if (window.location.href === url) return;
    var anchor = document.createElement('a');
    anchor.href = url;
    anchor.style.display = 'none';
    var parent = document.body || document.documentElement;
    if (!parent) {
      window.location.href = url;
      return;
    }
    parent.appendChild(anchor);
    anchor.click();
    if (anchor.parentNode) anchor.parentNode.removeChild(anchor);
  } catch (e) {
    try { window.location.href = url; } catch (e2) {}
  }
})();
""".trimIndent()
        return navigate + "\n" + dismissNotificationToastsScript()
    }

    /** Asks the page-side route watcher to check for a newly created chat. */
    fun notifyRouteScript(): String =
        "(function(){try{if(window.__owuiNotifyRoute)window.__owuiNotifyRoute();}catch(e){}})();"

    /**
     * Encodes [value] as a JS string literal via JSON, plus escaping of HTML-significant and
     * line-separator characters so the script cannot break out of a script context.
     */
    fun jsStringLiteral(value: String): String {
        val json = Json.encodeToString(String.serializer(), value)
        return buildString(json.length + 16) {
            for (ch in json) {
                when (ch) {
                    '<' -> append("\\u003c")
                    '>' -> append("\\u003e")
                    '&' -> append("\\u0026")
                    '\u2028' -> append("\\u2028")
                    '\u2029' -> append("\\u2029")
                    else -> append(ch)
                }
            }
        }
    }
}
