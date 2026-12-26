// 内置扩展的测试，用假的浏览器接口运行原样的脚本：node --test src/test/bridge/bridge.test.mjs
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import vm from "node:vm";

const source = (name) => readFileSync(new URL(`../../main/assets/bridge/${name}`, import.meta.url), "utf8");

const event = () => {
  const listeners = [];
  return { addListener: (f) => listeners.push(f), fire: (...args) => listeners.map((f) => f(...args)).find((r) => r !== undefined) };
};

/** 够用的 Cookie 存储：按域名、路径和名字区分，能让写入或删除失败 */
class Cookies {
  list = [];
  stuck = false;
  matches(c, host) {
    const domain = c.domain.replace(/^\./, "");
    return host === domain || (!c.hostOnly && host.endsWith("." + domain));
  }
  async getAll({ url, domain }) {
    if (url) return this.list.filter((c) => this.matches(c, new URL(url).hostname));
    return this.list.filter((c) => (c.domain.replace(/^\./, "") + "").match(new RegExp(`(^|\\.)${domain}$`)));
  }
  async set({ url, name, value, domain, path }) {
    if (value === "bad") throw new Error("bad");
    const c = { name, value, path, hostOnly: !domain, domain: domain ? "." + domain.replace(/^\./, "") : new URL(url).hostname };
    this.list = this.list.filter((o) => !(o.name === name && o.domain === c.domain && o.path === path));
    this.list.push(c);
  }
  async remove({ url, name }) {
    if (this.stuck) return;
    const i = this.list.findIndex((c) => c.name === name && this.matches(c, new URL(url).hostname));
    if (i >= 0) this.list.splice(i, 1);
  }
}

const background = () => {
  const posted = [];
  const filters = {};
  const native = { onMessage: event(), postMessage: (m) => posted.push(m) };
  const web = { onBeforeRequest: event(), onBeforeSendHeaders: event(), onHeadersReceived: event() };
  const cookies = new Cookies();
  const messages = event();
  const browser = {
    runtime: { connectNative: () => native, onMessage: messages },
    proxy: { onRequest: event() },
    extension: { isAllowedIncognitoAccess: async () => true },
    webRequest: {
      ...web,
      filterResponseData(id) {
        const filter = { write: (bytes) => { filter.text = new TextDecoder().decode(bytes); }, close() {} };
        return (filters[id] = filter);
      },
    },
    cookies,
  };
  vm.runInNewContext(source("background.js"), { browser, console: { error() {} }, TextEncoder });
  let id = 0;
  const ask = async (m) => {
    const mine = ++id;
    native.onMessage.fire({ ...m, id: mine });
    for (;;) {
      const reply = posted.find((p) => p.type === "reply" && p.id === mine);
      if (reply) return reply;
      await new Promise(setImmediate);
    }
  };
  const header = (name, value) => (value ? [{ name, value }] : []);
  return {
    ask, cookies, filters, messages, posted,
    /** 标签打开一个网址，[page] 是标识请求头 */
    open: (tabId, url, page, requestId = `${tabId}`) => web.onBeforeSendHeaders.fire({
      tabId, url, requestId, type: "main_frame", requestHeaders: [{ name: "Accept", value: "*/*" }, ...header("X-WristWeb-Page", page)],
    }),
    openInBrowser: (tabId, url) => web.onBeforeSendHeaders.fire({
      tabId, url, type: "main_frame", requestHeaders: header("X-WristWeb-Browser", "1"),
    }),
    load: (tabId, url) => web.onBeforeRequest.fire({ tabId, url, type: "media" }),
    headers: (tabId, requestId, responseHeaders) => web.onHeadersReceived.fire({ tabId, requestId, type: "main_frame", responseHeaders }),
    seen: (page) => posted.filter((p) => p.type === "request" && p.page === page).map((p) => p.url),
  };
};

test("同一个网址的两个网页各收各的请求", async () => {
  const b = background();
  await b.ask({ type: "prepare", page: "a", url: "http://x/", sniff: true });
  await b.ask({ type: "prepare", page: "b", url: "http://x/", sniff: false });
  await b.ask({ type: "prepare", page: "c", url: "http://x/", sniff: true });
  assert.deepEqual([...b.open(1, "http://x/", "a").requestHeaders].map((h) => h.name), ["Accept"]);
  b.open(2, "http://x/", "b");
  b.open(3, "http://x/", "c");
  b.load(1, "http://x/1.mp3");
  b.load(2, "http://x/2.mp3");
  b.load(3, "http://x/3.mp3");
  assert.deepEqual(b.seen("a"), ["http://x/", "http://x/1.mp3"]);
  assert.deepEqual(b.seen("b"), []);
  assert.deepEqual(b.seen("c"), ["http://x/", "http://x/3.mp3"]);
  await b.ask({ type: "forget", page: "a" });
  b.load(1, "http://x/late.mp3");
  assert.equal(b.seen("a").length, 2);
});

test("后来的网页不会清掉前一个等着替换的内容", async () => {
  const b = background();
  await b.ask({ type: "prepare", page: "a", url: "http://x/", html: "甲" });
  await b.ask({ type: "prepare", page: "b", url: "http://x/" });
  await b.ask({ type: "prepare", page: "c", url: "http://x/", html: "丙" });
  b.open(2, "http://x/", "b", "r2");
  b.open(3, "http://x/", "c", "r3");
  b.open(1, "http://x/", "a", "r1");
  assert.equal(b.filters.r2, undefined);
  b.filters.r1.onstart();
  b.filters.r3.onstart();
  assert.equal(b.filters.r1.text, "甲");
  assert.equal(b.filters.r3.text, "丙");
  b.filters.r1.onerror();
  assert.equal(b.posted.at(-1).page, "a");
  const type = (tab, request) => b.headers(tab, request, [{ name: "Content-Type", value: "text/html; charset=gbk" }]).responseHeaders[0].value;
  assert.match(type(1, "r1"), /utf-8/);
  assert.match(type(2, "r2"), /gbk/);
});

test("没有网址的网页报到之前的请求会补上，别的标签的不会混进来", async () => {
  const b = background();
  b.openInBrowser(9, "http://browser/");
  await b.ask({ type: "prepare", page: "a", url: "", sniff: true });
  b.load(5, "http://x/early.mp3");
  b.load(6, "http://x/other.mp3");
  b.load(9, "http://browser/1.mp3");
  b.messages.fire({ page: "a" }, { tab: { id: 5 } });
  b.load(5, "http://x/later.mp3");
  assert.deepEqual(b.seen("a"), ["http://x/early.mp3", "http://x/later.mp3"]);
});

test("恢复的浏览器标签不会被当成应用的网页", async () => {
  const b = background();
  await b.ask({ type: "prepare", page: "a", url: "http://x/", sniff: true });
  await b.ask({ type: "restore", url: "http://x/" });
  b.open(1, "http://x/", "a");
  b.open(2, "http://x/");
  b.load(2, "http://x/2.mp3");
  assert.deepEqual(b.seen("a"), ["http://x/"]);
});

test("清除后旧的登录不再出现，别的网站不受影响", async () => {
  const b = background();
  const page = { type: "prepare", page: "a", url: "http://www.x.com/", domain: "x.com" };
  await b.ask({ ...page, cookies: "sid=A" });
  await b.cookies.set({ url: "http://m.x.com/", name: "sid", value: "M", path: "/" });
  await b.cookies.set({ url: "http://notx.com/", name: "sid", value: "other", path: "/" });
  await b.ask({ ...page, clear: ["x.com"], cookies: "" });
  assert.equal((await b.ask({ type: "cookies", url: page.url })).result, "");
  assert.equal((await b.ask({ type: "cookies", url: "http://m.x.com/" })).result, "");
  assert.equal((await b.ask({ type: "cookies", url: "http://notx.com/" })).result, "sid=other");
  await b.ask({ ...page, cookies: "sid=B" });
  assert.equal((await b.ask({ type: "cookies", url: page.url })).result, "sid=B");
});

test("换账号时改网站自己存的那一份，不会两份一起发", async () => {
  const b = background();
  await b.cookies.set({ url: "http://www.x.com/", name: "sid", value: "A", path: "/" });
  await b.ask({ type: "prepare", page: "a", url: "http://www.x.com/", domain: "x.com", cookies: "sid=B; new=1" });
  assert.equal((await b.ask({ type: "cookies", url: "http://www.x.com/" })).result, "sid=B; new=1");
});

test("清不掉要报错，写不全要说明", async () => {
  const b = background();
  await b.ask({ type: "prepare", page: "a", url: "http://x.com/", cookies: "sid=A" });
  assert.equal((await b.ask({ type: "prepare", page: "b", url: "http://x.com/", cookies: "k=bad" })).result, false);
  b.cookies.stuck = true;
  assert.ok((await b.ask({ type: "prepare", page: "c", url: "http://x.com/", clear: ["x.com"] })).error);
});

// ---- page.js ----

/** [images] 是网页里的图片：{ src, width, height }；[encoded] 决定每个地址压缩后多长 */
const page = (images = [], encoded = () => 100) => {
  const posted = [];
  const port = { onMessage: event(), postMessage: (m) => posted.push(m) };
  const calls = { fetch: 0, decode: 0, resized: [], canvases: [], active: 0, most: 0 };
  const element = (extra = {}) => ({ attributes: {}, setAttribute(k, v) { this.attributes[k] = v; }, removeAttribute(k) { delete this.attributes[k]; }, ...extra });
  const originals = images.map((i) => element({ currentSrc: i.src, dataset: {}, naturalWidth: i.width ?? 0, naturalHeight: i.height ?? 0 }));
  const copies = images.map(() => element());
  const copy = {
    outerHTML: "<html></html>",
    querySelectorAll: (q) => (q === "img" ? copies : []),
    querySelector: () => ({ prepend() {} }),
  };
  const document = {
    documentElement: { cloneNode: () => copy },
    querySelectorAll: () => originals,
    styleSheets: [],
    baseURI: "http://x/",
    addEventListener() {},
    createElement: (tag) => (tag !== "canvas" ? element() : {
      getContext: () => ({ drawImage(b) { this.url = b.url; } }),
      toDataURL() { calls.canvases.push([this.width, this.height]); return "d".repeat(encoded(calls.last)); },
    }),
  };
  const context = vm.createContext({
    browser: { runtime: { connectNative: () => port, sendMessage: async () => {} } },
    document, AbortController, setTimeout, clearTimeout, console,
    fetch: async (url) => {
      calls.fetch++;
      calls.most = Math.max(calls.most, ++calls.active);
      await new Promise(setImmediate);
      calls.active--;
      const size = images.find((i) => i.src === url)?.bytes ?? 10;
      return { ok: true, headers: { get: () => null }, blob: async () => ({ type: "image/png", size, url }) };
    },
    createImageBitmap: async (blob, options) => {
      calls.decode++;
      calls.last = blob.url;
      if (options) calls.resized.push([options.resizeWidth, options.resizeHeight]);
      const image = images.find((i) => i.src === blob.url);
      return { width: options?.resizeWidth ?? image.real?.[0] ?? 100, height: options?.resizeHeight ?? image.real?.[1] ?? 100, url: blob.url, close() {} };
    },
  });
  vm.runInContext("var window = globalThis; window.wrappedJSObject = globalThis;", context);
  vm.runInContext(source("page.js"), context);
  return {
    calls, copies,
    ask: async (m) => {
      port.onMessage.fire({ id: 1, ...m });
      while (!posted.length) await new Promise(setImmediate);
      return posted.pop();
    },
  };
};

test("只有脚本本身写错才不用重试", async () => {
  const p = page();
  assert.equal((await p.ask({ js: "1 +* 2" })).fatal, true);
  assert.equal((await p.ask({ js: "JSON.parse('')" })).fatal, false);
  assert.equal((await p.ask({ js: "missing.value" })).fatal, false);
  assert.deepEqual({ ...(await p.ask({ js: "''" })) }, { id: 1, result: '""' });
  assert.equal((await p.ask({ js: "[1,'a']" })).result, '[1,"a"]');
});

test("同一张图只下载和解码一次，每处都能显示", async () => {
  const p = page(Array.from({ length: 24 }, () => ({ src: "http://x/a.png", width: 1600, height: 800 })));
  await p.ask({ snapshot: true });
  assert.equal(p.calls.fetch, 1);
  assert.equal(p.calls.decode, 1);
  assert.deepEqual(p.calls.resized, [[800, 400]]);
  assert.ok(p.copies.every((c) => c.attributes.src));
});

test("一张放不下，后面的小图还能放", async () => {
  const p = page(
    ["big", "1", "2", "3", "4"].map((n) => ({ src: `http://x/${n}` })),
    (url) => (url.endsWith("big") ? 7e6 : 100),
  );
  await p.ask({ snapshot: true });
  assert.deepEqual(p.copies.map((c) => !!c.attributes.src), [false, true, true, true, true]);
});

test("总量不超过上限，原图太大的不解码", async () => {
  const many = page(Array.from({ length: 10 }, (_, i) => ({ src: `http://x/${i}` })), () => 1e6);
  await many.ask({ snapshot: true });
  assert.equal(many.copies.filter((c) => c.attributes.src).length, 6);
  const huge = page([{ src: "http://x/huge", bytes: 2e7 }]);
  await huge.ask({ snapshot: true });
  assert.equal(huge.calls.decode, 0);
});

test("长图的总像素有上限", async () => {
  const p = page([{ src: "http://x/known", width: 600, height: 20000 }, { src: "http://x/unknown", real: [600, 20000] }]);
  await p.ask({ snapshot: true });
  assert.equal(p.calls.canvases.length, 2);
  for (const [w, h] of p.calls.canvases) {
    assert.ok(w * h <= 4e6 && h <= 12000, `${w}×${h}`);
    assert.ok(Math.abs(h / w - 20000 / 600) < 0.5);
  }
});
