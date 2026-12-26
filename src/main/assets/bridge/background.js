"use strict";
// 网页分三种（见 Page.kt 的 Profile）：
// 受限网页在隐私模式里，请求带 incognito；浏览器的标签在第一次请求时由 BROWSER 请求头认出来；其余是给应用执行脚本用的
const app = browser.runtime.connectNative("background");
const all = { urls: ["<all_urls>"] };
const bare = (url) => url.split("#")[0];

// ---- 受限网页：所有连接都走 PublicProxy，只能到公网 ----
let guard = { port: 9 }; // 还没收到代理地址时哪里都连不上
browser.proxy.onRequest.addListener(
  (d) => (d.incognito ? { type: "socks", host: "127.0.0.1", proxyDNS: true, ...guard } : undefined),
  all,
);

const BROWSER = "x-wristweb-browser";
const browserTabs = new Set();
// 浏览器恢复标签时没法带请求头，先记下网址，下一个打开它的新标签就是
let restoring = null;
const scripted = (d) => !d.incognito && !browserTabs.has(d.tabId);

browser.webRequest.onBeforeSendHeaders.addListener((d) => {
  if (d.incognito) {
    // 代理没生效就不发出去。Gecko 规定 localhost 不走代理，也在这里拦下
    if (d.proxyInfo?.type === "socks") return {};
    // 主页面被取消时内核不会报错，要自己通知
    if (d.type === "main_frame") app.postMessage({ type: "refused", url: d.url });
    return { cancel: true };
  }
  if (d.type !== "main_frame") return {};
  const headers = d.requestHeaders.filter((h) => h.name.toLowerCase() !== BROWSER);
  if (headers.length !== d.requestHeaders.length) {
    browserTabs.add(d.tabId);
    return { requestHeaders: headers };
  }
  if (sniff && scripted(d)) app.postMessage({ type: "request", url: d.url });
  return {};
}, all, ["blocking", "requestHeaders"]);

// ---- 给应用执行脚本的网页：嗅探请求、换掉网页内容 ----
let sniff = false;
// 下一次打开 url 时用这份网页代替服务器返回的内容，这样网页的来源、相对地址和 Cookie 都是对的
let replacement = null;
let replaced = null;

browser.webRequest.onBeforeRequest.addListener((d) => {
  if (restoring && !d.incognito && d.type === "main_frame" && bare(d.url) === bare(restoring)) {
    restoring = null;
    browserTabs.add(d.tabId);
  }
  if (!scripted(d)) return;
  if (d.type !== "main_frame") {
    if (sniff) app.postMessage({ type: "request", url: d.url });
    return;
  }
  if (!replacement || bare(d.url) !== bare(replacement.url)) return;
  const html = replacement.html;
  replacement = null;
  replaced = d.requestId;
  const filter = browser.webRequest.filterResponseData(d.requestId);
  filter.onstart = () => {
    filter.write(new TextEncoder().encode(html));
    filter.close();
  };
  filter.onerror = () => app.postMessage({ type: "replaceFailed" });
}, all, ["blocking"]);

browser.webRequest.onHeadersReceived.addListener((d) => {
  if (!scripted(d)) return {};
  // 去掉内容安全策略，否则很多网站里执行不了应用给的脚本
  let headers = d.responseHeaders.filter((h) => !/^content-security-policy/i.test(h.name));
  if (d.requestId === replaced) {
    // 换上去的网页是 UTF-8，不能沿用原来声明的编码，也不能被当成下载
    headers = headers.filter((h) => !/^content-(type|disposition)$/i.test(h.name));
    headers.push({ name: "Content-Type", value: "text/html; charset=utf-8" });
  }
  return { responseHeaders: headers };
}, { urls: ["<all_urls>"], types: ["main_frame"] }, ["blocking", "responseHeaders"]);

app.onMessage.addListener(async (m) => {
  let result = null;
  try {
    if (m.type === "guard") {
      const { port, username, password } = m;
      guard = { port, username, password };
      result = await browser.extension.isAllowedIncognitoAccess();
    } else if (m.type === "restore") {
      restoring = m.url;
    } else if (m.type === "prepare") {
      sniff = !!m.sniff;
      replacement = m.html == null ? null : { url: m.url, html: m.html };
      for (const part of (m.cookies || "").split(";")) {
        const at = part.indexOf("=");
        if (at <= 0) continue;
        await browser.cookies.set({
          url: m.url, name: part.slice(0, at).trim(), value: part.slice(at + 1).trim(), path: "/",
          domain: m.domain || undefined,
        }).catch(() => {});
      }
    } else if (m.type === "cookies") {
      const list = await browser.cookies.getAll({ url: m.url });
      result = list.map((c) => `${c.name}=${c.value}`).join("; ");
    }
  } catch (e) {
    console.error(String(e));
  }
  app.postMessage({ type: "reply", id: m.id, result });
});
