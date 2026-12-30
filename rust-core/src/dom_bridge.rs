//! Minimal Rust-backed DOMParser + CSS selector bridge using `scraper` (html5ever).
//! Exposes a lightweight JSON tree / selector API to QuickJS so all sergPlayer
//! parsers (`rutor`, `torrentkino`, `nnmclub`, `megapeer`, `seasonvar`, `filmix`, etc.)
//! run identically without Chromium WebView.

use scraper::{ElementRef, Html, Selector};
use serde_json::{Value, json};
use std::collections::{HashMap, HashSet};

#[derive(Default)]
pub struct DomStore {
    next_id: u64,
    docs: HashMap<u64, Html>,
    removed: HashMap<u64, HashSet<String>>,
    replaced: HashMap<u64, HashMap<String, String>>,
    attr_overrides: HashMap<u64, HashMap<String, HashMap<String, Option<String>>>>,
}

impl DomStore {
    pub fn parse_html(&mut self, html: &str) -> u64 {
        // Evict oldest doc only (FIFO) instead of wiping all active docs mid-scrape.
        if self.docs.len() >= 48
            && let Some(&oldest) = self.docs.keys().min()
        {
            self.free_doc(oldest);
        }
        self.next_id += 1;
        let id = self.next_id;
        self.docs.insert(id, Html::parse_document(html));
        id
    }

    pub fn free_doc(&mut self, id: u64) {
        self.docs.remove(&id);
        self.removed.remove(&id);
        self.replaced.remove(&id);
        self.attr_overrides.remove(&id);
    }

    pub fn clear(&mut self) {
        self.docs.clear();
        self.removed.clear();
        self.replaced.clear();
        self.attr_overrides.clear();
    }

    pub fn remove_node(&mut self, doc_id: u64, node_path: &str) {
        if node_path.is_empty() || node_path == "root" {
            return;
        }
        self.removed
            .entry(doc_id)
            .or_default()
            .insert(node_path.to_string());
    }

    pub fn replace_node_with_text(&mut self, doc_id: u64, node_path: &str, text: &str) {
        if node_path.is_empty() || node_path == "root" {
            return;
        }
        self.replaced
            .entry(doc_id)
            .or_default()
            .insert(node_path.to_string(), text.to_string());
    }

    pub fn set_attr(&mut self, doc_id: u64, node_path: &str, name: &str, val: Option<String>) {
        self.attr_overrides
            .entry(doc_id)
            .or_default()
            .entry(node_path.to_string())
            .or_default()
            .insert(name.to_lowercase(), val);
    }

    fn is_path_removed(&self, doc_id: u64, path: &str) -> bool {
        let Some(set) = self.removed.get(&doc_id) else {
            return false;
        };
        if set.contains(path) {
            return true;
        }
        // Check ancestor prefix
        for rem in set {
            if path.len() > rem.len()
                && path.starts_with(rem.as_str())
                && path.as_bytes().get(rem.len()) == Some(&b'.')
            {
                return true;
            }
        }
        false
    }

    /// Queries elements under a document (or under a specific node path encoded as dot-separated child indices).
    pub fn query_all(&self, doc_id: u64, node_path: &str, selector: &str) -> Vec<String> {
        let Some(doc) = self.docs.get(&doc_id) else {
            return Vec::new();
        };
        let Ok(sel) = Selector::parse(selector) else {
            return Vec::new();
        };
        if node_path.is_empty() || node_path == "root" {
            return doc
                .select(&sel)
                .map(|el| element_path(doc.root_element(), el))
                .filter(|p| !self.is_path_removed(doc_id, p))
                .collect();
        }
        if self.is_path_removed(doc_id, node_path) {
            return Vec::new();
        }
        let Some(base) = resolve_path(doc, node_path) else {
            return Vec::new();
        };
        base.select(&sel)
            .filter(|el| el.id() != base.id())
            .map(|el| element_path(doc.root_element(), el))
            .filter(|p| !self.is_path_removed(doc_id, p))
            .collect()
    }

    pub fn node_info(&self, doc_id: u64, node_path: &str) -> Value {
        let Some(doc) = self.docs.get(&doc_id) else {
            return Value::Null;
        };
        let Some(el) = resolve_path(doc, node_path) else {
            return Value::Null;
        };
        let attrs: serde_json::Map<String, Value> = el
            .value()
            .attrs()
            .map(|(k, v)| (k.to_lowercase(), Value::String(v.to_string())))
            .collect();
        let text = el.text().collect::<String>();
        let next_sib_path = el
            .next_siblings()
            .find_map(ElementRef::wrap)
            .map(|sib| element_path(doc.root_element(), sib));
        let prev_sib_path = el
            .prev_siblings()
            .find_map(ElementRef::wrap)
            .map(|sib| element_path(doc.root_element(), sib));
        let parent_path = el
            .parent()
            .and_then(ElementRef::wrap)
            .map(|p| element_path(doc.root_element(), p));
        let children_paths: Vec<String> = el
            .children()
            .filter_map(ElementRef::wrap)
            .map(|c| element_path(doc.root_element(), c))
            .collect();
        json!({
            "path": node_path,
            "tagName": el.value().name().to_uppercase(),
            "textContent": text,
            "innerHTML": el.inner_html(),
            "outerHTML": el.html(),
            "attrs": attrs,
            "nextElementSibling": next_sib_path,
            "previousElementSibling": prev_sib_path,
            "parentElement": parent_path,
            "children": children_paths,
        })
    }

    pub fn get_attr(&self, doc_id: u64, node_path: &str, name: &str) -> Option<String> {
        let lower = name.to_lowercase();
        if let Some(ov) = self
            .attr_overrides
            .get(&doc_id)
            .and_then(|m| m.get(node_path))
            .and_then(|m| m.get(&lower))
        {
            return ov.clone();
        }
        let doc = self.docs.get(&doc_id)?;
        let el = resolve_path(doc, node_path)?;
        el.value().attr(&lower).map(|s| s.to_string())
    }

    pub fn get_text(&self, doc_id: u64, node_path: &str) -> String {
        let Some(doc) = self.docs.get(&doc_id) else {
            return String::new();
        };
        let Some(el) = resolve_path(doc, node_path) else {
            return String::new();
        };
        let has_mutations = self.removed.contains_key(&doc_id) || self.replaced.contains_key(&doc_id);
        if !has_mutations {
            return el.text().collect::<String>();
        }
        let mut out = String::new();
        self.collect_text_mutated(doc_id, doc.root_element(), el, &mut out);
        out
    }

    fn collect_text_mutated(
        &self,
        doc_id: u64,
        root: ElementRef<'_>,
        el: ElementRef<'_>,
        out: &mut String,
    ) {
        const MAX_DOM_DEPTH: usize = 128;
        enum Frame<'a> {
            Text(&'a str),
            Elem(ElementRef<'a>, String, usize),
        }

        let start_path = element_path(root, el);
        let mut stack: Vec<Frame<'_>> = Vec::with_capacity(64);
        stack.push(Frame::Elem(el, start_path, 0));

        while let Some(frame) = stack.pop() {
            match frame {
                Frame::Text(t) => out.push_str(t),
                Frame::Elem(cur_el, path, depth) => {
                    if depth > MAX_DOM_DEPTH || self.is_path_removed(doc_id, &path) {
                        continue;
                    }
                    if let Some(repl) = self.replaced.get(&doc_id).and_then(|m| m.get(&path)) {
                        out.push_str(repl);
                        continue;
                    }
                    let mut child_frames: Vec<Frame<'_>> = Vec::new();
                    let mut elem_idx = 0usize;
                    for child in cur_el.children() {
                        match child.value() {
                            scraper::Node::Text(t) => child_frames.push(Frame::Text(&t.text)),
                            scraper::Node::Element(_) => {
                                if let Some(child_el) = ElementRef::wrap(child) {
                                    let child_path = if path.is_empty() {
                                        elem_idx.to_string()
                                    } else {
                                        format!("{path}.{elem_idx}")
                                    };
                                    child_frames.push(Frame::Elem(child_el, child_path, depth + 1));
                                }
                                elem_idx += 1;
                            }
                            _ => {}
                        }
                    }
                    for f in child_frames.into_iter().rev() {
                        stack.push(f);
                    }
                }
            }
        }
    }

    pub fn get_inner_html(&self, doc_id: u64, node_path: &str) -> String {
        let Some(doc) = self.docs.get(&doc_id) else {
            return String::new();
        };
        let Some(el) = resolve_path(doc, node_path) else {
            return String::new();
        };
        let mut html = el.inner_html();
        if let Some(rem_set) = self.removed.get(&doc_id) {
            for rem_path in rem_set {
                if let Some(rem_el) = resolve_path(doc, rem_path) {
                    let snippet = rem_el.html();
                    if !snippet.is_empty() {
                        html = html.replace(&snippet, "");
                    }
                }
            }
        }
        html
    }

    pub fn matches(&self, doc_id: u64, node_path: &str, selector: &str) -> bool {
        let Some(doc) = self.docs.get(&doc_id) else {
            return false;
        };
        let Some(el) = resolve_path(doc, node_path) else {
            return false;
        };
        let Ok(sel) = Selector::parse(selector) else {
            return false;
        };
        sel.matches(&el)
    }

    pub fn closest(&self, doc_id: u64, node_path: &str, selector: &str) -> Option<String> {
        let doc = self.docs.get(&doc_id)?;
        let mut cur = Some(resolve_path(doc, node_path)?);
        let sel = Selector::parse(selector).ok()?;
        while let Some(el) = cur {
            if sel.matches(&el) {
                return Some(element_path(doc.root_element(), el));
            }
            cur = el.parent().and_then(ElementRef::wrap);
        }
        None
    }
}

/// Computes a deterministic element-child index path from `root` to `target`.
fn element_path(root: ElementRef<'_>, target: ElementRef<'_>) -> String {
    if root.id() == target.id() {
        return "root".to_string();
    }
    let mut rev: Vec<usize> = Vec::new();
    let mut cur = target;
    while cur.id() != root.id() {
        let Some(parent_node) = cur.parent() else {
            break;
        };
        let idx = parent_node
            .children()
            .filter_map(ElementRef::wrap)
            .position(|c| c.id() == cur.id())
            .unwrap_or(0);
        rev.push(idx);
        let Some(parent_el) = ElementRef::wrap(parent_node) else {
            break;
        };
        cur = parent_el;
    }
    rev.reverse();
    rev.into_iter()
        .map(|i| i.to_string())
        .collect::<Vec<_>>()
        .join(".")
}

fn resolve_path<'a>(doc: &'a Html, path: &str) -> Option<ElementRef<'a>> {
    if path.is_empty() || path == "root" {
        return Some(doc.root_element());
    }
    let mut cur = doc.root_element();
    for seg in path.split('.') {
        let idx: usize = seg.parse().ok()?;
        cur = cur.children().filter_map(ElementRef::wrap).nth(idx)?;
    }
    Some(cur)
}

pub type SharedDomStore = std::rc::Rc<std::cell::RefCell<DomStore>>;

/// JavaScript polyfill defining `DOMParser`, `URL`, `URLSearchParams`, `atob`,
/// `btoa`, `TextDecoder`, `TextEncoder`, `AbortController`, `crypto.subtle.digest`,
/// `fetch`, `localStorage`, and `setTimeout`/`clearTimeout` wired to native Rust hooks.
pub const JS_WEB_POLYFILLS: &str = r#"
(function(global) {
  function __makeElement(docId, path) {
    if (path === null || path === undefined || path === '') return null;
    var cached = null;
    function info() {
      if (!cached) {
        try { cached = JSON.parse(__spDomInfo(docId, path)); } catch (e) { cached = null; }
      }
      return cached;
    }
    var el = {
      __docId: docId,
      __path: path,
      get tagName() { var i = info(); return i ? i.tagName : ''; },
      get nodeName() { return this.tagName; },
      get textContent() { return __spDomText(docId, path); },
      set textContent(v) { if (cached) cached.textContent = String(v); },
      get innerText() { return this.textContent; },
      get innerHTML() { return __spDomInnerHtml(docId, path); },
      get outerHTML() { var i = info(); return i ? i.outerHTML : ''; },
      get id() { return this.getAttribute('id') || ''; },
      get className() { return this.getAttribute('class') || ''; },
      get href() { return this.getAttribute('href') || ''; },
      get src() { return this.getAttribute('src') || ''; },
      get nextElementSibling() { var i = info(); return i && i.nextElementSibling ? __makeElement(docId, i.nextElementSibling) : null; },
      get previousElementSibling() { var i = info(); return i && i.previousElementSibling ? __makeElement(docId, i.previousElementSibling) : null; },
      get parentElement() { var i = info(); return i && i.parentElement ? __makeElement(docId, i.parentElement) : null; },
      get parentNode() { return this.parentElement; },
      get children() { var i = info(); return i && i.children ? i.children.map(function(p){ return __makeElement(docId, p); }) : []; },
      get childNodes() { return this.children; },
      get firstElementChild() { var c = this.children; return c.length ? c[0] : null; },
      get lastElementChild() { var c = this.children; return c.length ? c[c.length - 1] : null; },
      getAttribute: function(name) {
        var v = __spDomAttr(docId, path, String(name || ''));
        return v === undefined ? null : v;
      },
      hasAttribute: function(name) { return this.getAttribute(name) !== null; },
      removeAttribute: function(name) { __spDomSetAttr(docId, path, String(name || ''), null); cached = null; },
      setAttribute: function(name, val) { __spDomSetAttr(docId, path, String(name || ''), String(val == null ? '' : val)); cached = null; },
      get attributes() {
        var i = info();
        if (!i || !i.attrs) return [];
        return Object.keys(i.attrs).map(function(k) { return { name: k, value: i.attrs[k] }; });
      },
      get dataset() {
        var out = {};
        var i = info();
        if (i && i.attrs) {
          Object.keys(i.attrs).forEach(function(k) {
            if (k.indexOf('data-') === 0) {
              var ck = k.slice(5).replace(/-([a-z])/g, function(_, c) { return c.toUpperCase(); });
              out[ck] = i.attrs[k];
            }
          });
        }
        return out;
      },
      querySelector: function(sel) {
        var list = __spDomQuery(docId, path, String(sel || ''));
        return list && list.length ? __makeElement(docId, list[0]) : null;
      },
      querySelectorAll: function(sel) {
        var list = __spDomQuery(docId, path, String(sel || '')) || [];
        return list.map(function(p) { return __makeElement(docId, p); });
      },
      getElementsByTagName: function(tag) { return this.querySelectorAll(tag); },
      getElementsByClassName: function(cls) { return this.querySelectorAll('.' + String(cls).trim().replace(/\s+/g, '.')); },
      matches: function(sel) { return __spDomMatches(docId, path, String(sel || '')); },
      closest: function(sel) {
        var p = __spDomClosest(docId, path, String(sel || ''));
        return p ? __makeElement(docId, p) : null;
      },
      cloneNode: function() {
        var html = this.outerHTML || '';
        if (!html) return __makeElement(docId, path);
        var clonedId = __spDomParse(html);
        var body = __makeElement(clonedId, 'root').querySelector('body');
        return (body && body.firstElementChild) ? body.firstElementChild : __makeElement(clonedId, 'root');
      },
      remove: function() { __spDomRemove(docId, path); cached = null; },
      replaceWith: function() {
        var txt = '';
        for (var a = 0; a < arguments.length; a++) {
          var v = arguments[a];
          txt += (v && typeof v === 'object' && v.textContent !== undefined) ? String(v.textContent) : String(v == null ? '' : v);
        }
        __spDomReplaceWith(docId, path, txt);
        cached = null;
      },
      appendChild: function(c) { return c; },
      removeChild: function(c) { if (c && c.__docId !== undefined && c.__path) __spDomRemove(c.__docId, c.__path); return c; },
      insertBefore: function(n) { return n; },
      get classList() {
        var self = this;
        function list() { return String(self.className || '').trim().split(/\s+/).filter(Boolean); }
        return {
          contains: function(c) { return list().indexOf(c) >= 0; },
          add: function() {},
          remove: function() {},
          toggle: function() { return false; }
        };
      }
    };
    return el;
  }

  function DOMParser() {}
  DOMParser.prototype.parseFromString = function(html, type) {
    var docId = __spDomParse(String(html == null ? '' : html));
    var root = __makeElement(docId, 'root');
    return {
      __docId: docId,
      documentElement: root,
      get body() { return root.querySelector('body') || root; },
      get head() { return root.querySelector('head') || root; },
      get title() { var t = root.querySelector('title'); return t ? t.textContent : ''; },
      querySelector: function(sel) { return root.querySelector(sel); },
      querySelectorAll: function(sel) { return root.querySelectorAll(sel); },
      getElementById: function(id) { return root.querySelector('#' + String(id)); },
      getElementsByTagName: function(tag) { return root.querySelectorAll(tag); },
      getElementsByClassName: function(cls) { return root.querySelectorAll('.' + String(cls).trim().replace(/\s+/g, '.')); }
    };
  };
  global.DOMParser = DOMParser;

  function URLSearchParams(init) {
    this._pairs = [];
    if (typeof init === 'string') {
      var s = init.charAt(0) === '?' ? init.slice(1) : init;
      if (s) {
        s.split('&').forEach(function(part) {
          if (!part) return;
          var eq = part.indexOf('=');
          var k = eq < 0 ? part : part.slice(0, eq);
          var v = eq < 0 ? '' : part.slice(eq + 1);
          this._pairs.push([decodeURIComponent(k.replace(/\+/g, ' ')), decodeURIComponent(v.replace(/\+/g, ' '))]);
        }, this);
      }
    } else if (init && typeof init === 'object') {
      if (Array.isArray(init)) {
        init.forEach(function(kv) { this._pairs.push([String(kv[0]), String(kv[1])]); }, this);
      } else {
        Object.keys(init).forEach(function(k) { this._pairs.push([k, String(init[k])]); }, this);
      }
    }
  }
  URLSearchParams.prototype.get = function(k) {
    for (var i = 0; i < this._pairs.length; i++) if (this._pairs[i][0] === k) return this._pairs[i][1];
    return null;
  };
  URLSearchParams.prototype.getAll = function(k) {
    return this._pairs.filter(function(p) { return p[0] === k; }).map(function(p) { return p[1]; });
  };
  URLSearchParams.prototype.has = function(k) { return this.get(k) !== null; };
  URLSearchParams.prototype.set = function(k, v) {
    this.delete(k);
    this._pairs.push([String(k), String(v)]);
  };
  URLSearchParams.prototype.append = function(k, v) { this._pairs.push([String(k), String(v)]); };
  URLSearchParams.prototype.delete = function(k) {
    this._pairs = this._pairs.filter(function(p) { return p[0] !== k; });
  };
  URLSearchParams.prototype.toString = function() {
    return this._pairs.map(function(p) {
      return encodeURIComponent(p[0]) + '=' + encodeURIComponent(p[1]);
    }).join('&');
  };
  URLSearchParams.prototype.forEach = function(cb) {
    this._pairs.forEach(function(p) { cb(p[1], p[0], this); }, this);
  };
  global.URLSearchParams = URLSearchParams;

  function URL(input, base) {
    var parsed = JSON.parse(__spParseUrl(String(input || ''), base ? String(base) : ''));
    if (parsed.error) throw new TypeError(parsed.error);
    this.href = parsed.href;
    this.protocol = parsed.protocol;
    this.username = parsed.username;
    this.password = parsed.password;
    this.host = parsed.host;
    this.hostname = parsed.hostname;
    this.port = parsed.port;
    this.pathname = parsed.pathname;
    this.search = parsed.search;
    this.hash = parsed.hash;
    this.origin = parsed.origin;
    this.searchParams = new URLSearchParams(this.search);
  }
  URL.prototype.toString = function() { return this.href; };
  URL.prototype.toJSON = function() { return this.href; };
  global.URL = URL;

  global.atob = function(s) { return __spAtob(String(s || '')); };
  global.btoa = function(s) { return __spBtoa(String(s || '')); };

  function TextDecoder(label) { this.encoding = String(label || 'utf-8').toLowerCase(); }
  TextDecoder.prototype.decode = function(input) {
    if (input === undefined || input === null) return '';
    var arr;
    if (input instanceof ArrayBuffer) arr = new Uint8Array(input);
    else if (ArrayBuffer.isView(input)) arr = new Uint8Array(input.buffer, input.byteOffset, input.byteLength);
    else arr = new Uint8Array(input);
    return __spDecodeBytes(Array.from(arr), this.encoding);
  };
  global.TextDecoder = TextDecoder;

  function TextEncoder() { this.encoding = 'utf-8'; }
  TextEncoder.prototype.encode = function(str) {
    var bytes = __spEncodeUtf8(String(str == null ? '' : str));
    return new Uint8Array(bytes);
  };
  global.TextEncoder = TextEncoder;

  function AbortController() {
    this.signal = {
      aborted: false,
      _listeners: [],
      addEventListener: function(ev, fn) { if (ev === 'abort' && typeof fn === 'function') this._listeners.push(fn); },
      removeEventListener: function(ev, fn) { this._listeners = this._listeners.filter(function(f) { return f !== fn; }); }
    };
  }
  AbortController.prototype.abort = function() {
    this.signal.aborted = true;
    this.signal._listeners.slice().forEach(function(fn) { try { fn(); } catch(e){} });
  };
  global.AbortController = AbortController;

  global.crypto = {
    subtle: {
      digest: function(alg, data) {
        var bytes;
        if (data instanceof ArrayBuffer) bytes = new Uint8Array(data);
        else if (ArrayBuffer.isView(data)) bytes = new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
        else bytes = new Uint8Array([]);
        var digestBytes = __spSha256(Array.from(bytes));
        return Promise.resolve(new Uint8Array(digestBytes).buffer);
      }
    }
  };

  var _timerSeq = 1;
  var _timers = {};
  global.__spPumpTimers = function() {
    var now = Date.now();
    var fired = 0;
    var nextDue = -1;
    var keys = Object.keys(_timers);
    for (var i = 0; i < keys.length; i++) {
      var id = keys[i];
      var t = _timers[id];
      if (!t || t.cleared) { delete _timers[id]; continue; }
      if (t.due <= now) {
        delete _timers[id];
        fired++;
        try { t.fn(); } catch(e) {}
      } else if (nextDue < 0 || t.due < nextDue) {
        nextDue = t.due;
      }
    }
    return JSON.stringify({ fired: fired, nextDueMs: nextDue < 0 ? -1 : Math.max(0, nextDue - Date.now()) });
  };
  global.__spClearAllTimers = function() { _timers = {}; };
  global.setTimeout = function(fn, ms) {
    var id = _timerSeq++;
    var delay = Math.max(0, Number(ms) || 0);
    if (typeof fn === 'function') {
      _timers[id] = { fn: fn, due: Date.now() + delay, cleared: false };
      if (delay === 0) {
        Promise.resolve().then(function() {
          var t = _timers[id];
          if (t && !t.cleared) {
            delete _timers[id];
            try { t.fn(); } catch(e) {}
          }
        });
      }
    }
    return id;
  };
  global.clearTimeout = function(id) {
    if (_timers[id]) { _timers[id].cleared = true; delete _timers[id]; }
  };
  global.setInterval = function() { return _timerSeq++; };
  global.clearInterval = function() {};

  function __b64ToBytes(b64) {
    var bin = atob(String(b64 || ''));
    var out = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i) & 0xff;
    return out;
  }

  global.fetch = function(url, opts) {
    var o = opts || {};
    var resJson = _polyNativeFetch(JSON.stringify({
      url: String(url),
      method: o.method ? String(o.method) : 'GET',
      headers: o.headers || {},
      body: o.body != null ? String(o.body) : null,
      timeoutMs: o.timeoutMs || 25000,
      rawFetch: true,
      callerMod: '__global__'
    }));
    var res = JSON.parse(resJson);
    if (!res.ok) return Promise.reject(new Error(res.error || 'Network error'));
    var status = Number(res.status) || 200;
    var hdrs = res.headers || {};
    var bodyB64 = res.bodyBase64 || '';
    var bodyText = null;
    function getText() {
      if (bodyText === null) {
        if (res.text !== undefined && res.text !== null) bodyText = String(res.text);
        else bodyText = new TextDecoder('utf-8').decode(__b64ToBytes(bodyB64));
      }
      return bodyText;
    }
    var respObj = {
      ok: status >= 200 && status < 300,
      status: status,
      statusText: status >= 200 && status < 300 ? 'OK' : ('HTTP ' + status),
      url: String(res.url || url),
      headers: {
        get: function(k) {
          var lk = String(k || '').toLowerCase();
          return hdrs[lk] !== undefined ? String(hdrs[lk]) : null;
        }
      },
      text: function() { return Promise.resolve(getText()); },
      json: function() { try { return Promise.resolve(JSON.parse(getText())); } catch (e) { return Promise.reject(e); } },
      arrayBuffer: function() { return Promise.resolve(__b64ToBytes(bodyB64).buffer); }
    };
    return Promise.resolve(respObj);
  };

  var _polyNativeFetch = global.__spNativeFetch;
  var _polyKvGet = global.__spKvGet;
  var _polyKvSet = global.__spKvSet;
  var _polyKvDel = global.__spKvDel;

  global.localStorage = {
    getItem: function(k) { return _polyKvGet('ls', String(k)); },
    setItem: function(k, v) { _polyKvSet('ls', String(k), String(v)); },
    removeItem: function(k) { _polyKvDel('ls', String(k)); }
  };

  if (!global.console) global.console = {};
  if (!global.console.log) global.console.log = function() {};
  if (!global.console.warn) global.console.warn = function() {};
  if (!global.console.error) global.console.error = function() {};
  if (!global.window) global.window = global;
  if (!global.self) global.self = global;
  if (!global.globalThis) global.globalThis = global;
})(typeof globalThis !== 'undefined' ? globalThis : this);
"#;
