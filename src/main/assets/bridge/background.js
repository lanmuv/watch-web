"use strict";
// 网页分三种（见 Page.kt 的 Profile）：
// 受限网页在隐私模式里，请求带 incognito；浏览器的标签和给应用执行脚本的网页，在第一次请求时由请求头认出来
const app = browser.runtime.connectNative("background");
const all = { urls: ["<all_urls>"] };
const bare = (url) => url.split("#")[0];

// ---- 受限网页：所有连接都走 PublicProxy，只能到公网 ----
let guard = { port: 9 }; // 还没收到代理地址时哪里都连不上
browser.proxy.onRequest.addListener(
  (d) => (d.incognito ? { type: "socks", host: "127.0.0.1", proxyDNS: true, ...guard } : undefined),
  all,
);

// ---- 认出每个标签是谁的 ----
const BROWSER = "x-wristweb-browser";
const PAGE = "x-wristweb-page";
const browserTabs = new Set();
// 浏览器恢复标签时没法带请求头，先记下网址，下一个打开它的新标签就是
let restoring = null;

// 给应用执行脚本的网页，按应用给的标识各记各的：几个网页可能同时开着，嗅探和换内容不能串
const pages = new Map(); // 标识 → { id, sniff, html, tab }
const tabs = new Map(); // 标签 → 同一份
// 没有网址的网页（data:）不经过 webRequest，要等 page.js 报到才知道是哪个标签，这之前的请求先留着
const early = new Map();
const EARLY_MAX = 200;

const bind = (page, tab) => {
  if (page.tab === tab) return;
  if (page.tab !== undefined) tabs.delete(page.tab);
  page.tab = tab;
  tabs.set(tab, page);
  const missed = early.get(tab) || [];
  early.delete(tab);
  missed.forEach((url) => report(page, url));
  if (![...pages.values()].some((p) => p.tab === undefined)) early.clear();
};
const report = (page, url) => {
  if (page.sniff) app.postMessage({ type: "request", page: page.id, url });
};
const forget = (id) => {
  const page = pages.get(id);
  if (!page) return;
  pages.delete(id);
  if (page.tab !== undefined) tabs.delete(page.tab);
  if (!pages.size) early.clear();
};

browser.runtime.onMessage.addListener((m, sender) => {
  const page = pages.get(m.page);
  if (page && sender.tab) bind(page, sender.tab.id);
});

/** 用这份网页代替服务器返回的内容，这样网页的来源、相对地址和 Cookie 都是对的 */
const replace = (page, requestId) => {
  const html = page.html;
  page.html = null;
  page.replaced = requestId;
  const failed = () => app.postMessage({ type: "replaceFailed", page: page.id });
  try {
    const filter = browser.webRequest.filterResponseData(requestId);
    filter.onstart = () => {
      filter.write(new TextEncoder().encode(html));
      filter.close();
    };
    filter.onerror = failed;
  } catch (e) {
    failed();
  }
};

browser.webRequest.onBeforeSendHeaders.addListener((d) => {
  if (d.incognito) {
    // 代理没生效就不发出去。Gecko 规定 localhost 不走代理，也在这里拦下
    if (d.proxyInfo?.type === "socks") return {};
    // 主页面被取消时内核不会报错，要自己通知
    if (d.type === "main_frame") app.postMessage({ type: "refused", url: d.url });
    return { cancel: true };
  }
  if (d.type !== "main_frame") return {};
  let owner = null;
  const headers = d.requestHeaders.filter((h) => {
    const name = h.name.toLowerCase();
    if (name === BROWSER) browserTabs.add(d.tabId);
    else if (name === PAGE) owner = h.value;
    else return true;
    return false;
  });
  const marked = headers.length !== d.requestHeaders.length;
  const claimed = owner && pages.get(owner);
  if (claimed) bind(claimed, d.tabId);
  else if (!marked && restoring && !tabs.has(d.tabId) && bare(d.url) === bare(restoring)) {
    restoring = null;
    browserTabs.add(d.tabId);
  }
  const page = tabs.get(d.tabId);
  if (page) {
    report(page, d.url);
    if (page.html != null) replace(page, d.requestId);
  }
  return marked ? { requestHeaders: headers } : {};
}, all, ["blocking", "requestHeaders"]);

browser.webRequest.onBeforeRequest.addListener((d) => {
  if (d.incognito || d.type === "main_frame" || d.tabId < 0) return;
  const page = tabs.get(d.tabId);
  if (page) return report(page, d.url);
  if (browserTabs.has(d.tabId) || ![...pages.values()].some((p) => p.sniff && p.tab === undefined)) return;
  const list = early.get(d.tabId) || [];
  if (list.length < EARLY_MAX) list.push(d.url);
  early.set(d.tabId, list);
}, all);

browser.webRequest.onHeadersReceived.addListener((d) => {
  const page = d.incognito ? null : tabs.get(d.tabId);
  if (!page) return {};
  // 去掉内容安全策略，否则很多网站里执行不了应用给的脚本
  let headers = d.responseHeaders.filter((h) => !/^content-security-policy/i.test(h.name));
  if (d.requestId === page.replaced) {
    // 换上去的网页是 UTF-8，不能沿用原来声明的编码，也不能被当成下载
    headers = headers.filter((h) => !/^content-(type|disposition)$/i.test(h.name));
    headers.push({ name: "Content-Type", value: "text/html; charset=utf-8" });
  }
  return { responseHeaders: headers };
}, { urls: ["<all_urls>"], types: ["main_frame"] }, ["blocking", "responseHeaders"]);

// ---- Cookie ----
const address = (c) => `${c.secure ? "https" : "http"}://${c.domain.replace(/^\./, "")}${c.path}`;

/** 清掉一个域名和它的子域名。没清干净就报错：应用以为已经退出登录，不能悄悄留着 */
const clearCookies = async (domain) => {
  const find = () => browser.cookies.getAll({ domain, partitionKey: {} });
  for (const c of await find()) {
    await browser.cookies.remove({ url: address(c), name: c.name, storeId: c.storeId, partitionKey: c.partitionKey });
  }
  if ((await find()).length) throw new Error("Cookie 没有清除干净");
};

/** 返回有没有全部写进去 */
const setCookies = async (m) => {
  let complete = true;
  const current = await browser.cookies.getAll({ url: m.url });
  for (const part of (m.cookies || "").split(";")) {
    const at = part.indexOf("=");
    if (at <= 0) continue;
    const name = part.slice(0, at).trim();
    const value = part.slice(at + 1).trim();
    // 网站自己存过同名的就改那一份：另存一份的话两份会一起发出去，旧的也会被读回来
    const same = current.filter((c) => c.name === name);
    const targets = same.length
      ? same.filter((c) => c.value !== value).map((c) => ({
        url: address(c), name, value, path: c.path, domain: c.hostOnly ? undefined : c.domain, storeId: c.storeId,
        secure: c.secure, httpOnly: c.httpOnly, sameSite: c.sameSite, expirationDate: c.expirationDate,
      }))
      : [{ url: m.url, name, value, path: "/", domain: m.domain || undefined }];
    for (const target of targets) await browser.cookies.set(target).catch(() => { complete = false; });
  }
  return complete;
};

const handlers = {
  async guard({ port, username, password }) {
    guard = { port, username, password };
    return browser.extension.isAllowedIncognitoAccess();
  },
  async restore(m) {
    restoring = m.url;
  },
  async prepare(m) {
    pages.set(m.page, { id: m.page, sniff: !!m.sniff, html: m.html ?? null, tab: undefined });
    for (const domain of m.clear || []) await clearCookies(domain);
    return m.cookies ? setCookies(m) : true;
  },
  async forget(m) {
    forget(m.page);
  },
  async cookies(m) {
    const list = await browser.cookies.getAll({ url: m.url });
    return list.map((c) => `${c.name}=${c.value}`).join("; ");
  },
};

app.onMessage.addListener(async (m) => {
  const reply = { type: "reply", id: m.id, result: null };
  try {
    reply.result = (await handlers[m.type](m)) ?? null;
  } catch (e) {
    console.error(String(e));
    reply.error = String(e);
  }
  app.postMessage(reply);
});
