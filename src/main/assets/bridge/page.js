// 在网页自己的环境里执行脚本，把结果按 JSON 交回去（与 WebView.evaluateJavascript 的约定相同）
"use strict";
const port = browser.runtime.connectNative("page");
// 后台打开的网页不能出声
const mute = () => {
  const silence = (el) => { el.muted = true; };
  document.querySelectorAll("audio,video").forEach(silence);
  for (const type of ["loadstart", "play", "volumechange"]) {
    document.addEventListener(type, (e) => { if (!e.target.muted) silence(e.target); }, true);
  }
};

// ---- 离线网页：样式和缩小后的图片都放进一份 HTML，不留脚本 ----
const MAX_IMAGES = 6e6; // 图片总共占多少字符
const download = async (url) => {
  const abort = new AbortController();
  const timer = setTimeout(() => abort.abort(), 8000);
  try {
    const response = await fetch(url, { signal: abort.signal, credentials: "include" });
    if (!response.ok) throw new Error(String(response.status));
    return await response.blob();
  } finally {
    clearTimeout(timer);
  }
};
const shrink = async (blob) => {
  if (blob.type.includes("svg")) {
    return new Promise((done, fail) => {
      const reader = new FileReader();
      reader.onload = () => done(reader.result);
      reader.onerror = fail;
      reader.readAsDataURL(blob);
    });
  }
  const bitmap = await createImageBitmap(blob);
  const scale = Math.min(1, 800 / bitmap.width);
  const canvas = document.createElement("canvas");
  canvas.width = Math.max(1, bitmap.width * scale);
  canvas.height = Math.max(1, bitmap.height * scale);
  canvas.getContext("2d").drawImage(bitmap, 0, 0, canvas.width, canvas.height);
  bitmap.close();
  return canvas.toDataURL("image/webp", 0.75);
};
const styles = async () => {
  let css = "";
  let adopted = [];
  try {
    // 扩展的环境里不让直接读这一项
    adopted = [...window.wrappedJSObject.document.adoptedStyleSheets];
  } catch (e) { /* 没有就算了 */ }
  for (const sheet of [...document.styleSheets, ...adopted]) {
    if (sheet.disabled) continue;
    let text = "";
    try {
      text = [...sheet.cssRules].map((rule) => rule.cssText).join("\n");
    } catch (e) {
      // 别的网站的样式表不让直接读
      if (sheet.href) text = await download(sheet.href).then((blob) => blob.text()).catch(() => "");
    }
    const media = sheet.media?.mediaText;
    css += media ? `@media ${media}{${text}}\n` : text + "\n";
  }
  return css;
};
const snapshot = async () => {
  const copy = document.documentElement.cloneNode(true);
  const originals = [...document.querySelectorAll("img")];
  const images = [...copy.querySelectorAll("img")];
  let used = 0;
  let next = 0;
  const worker = async () => {
    while (next < images.length) {
      const i = next++;
      const from = originals[i];
      const url = from.currentSrc || from.dataset.src || from.src;
      for (const name of ["src", "srcset", "sizes", "loading"]) images[i].removeAttribute(name);
      if (!url || used > MAX_IMAGES) continue;
      try {
        const data = await shrink(await download(url));
        used += data.length;
        if (used <= MAX_IMAGES) images[i].setAttribute("src", data);
      } catch (e) { /* 这张图取不到就空着 */ }
    }
  };
  const [css] = await Promise.all([styles(), worker(), worker(), worker(), worker()]);
  copy.querySelectorAll("script,style,link,iframe,object,embed,base,source,template,noscript,video,audio,meta[http-equiv],meta[charset]")
    .forEach((el) => el.remove());
  const add = (tag, set) => {
    const el = document.createElement(tag);
    set(el);
    copy.querySelector("head").prepend(el);
  };
  add("style", (el) => { el.textContent = css.replace(/<\/style/gi, ""); });
  add("base", (el) => el.setAttribute("href", document.baseURI));
  add("meta", (el) => {
    el.setAttribute("http-equiv", "Content-Security-Policy");
    el.setAttribute("content", "default-src 'none'; img-src data:; style-src 'unsafe-inline'");
  });
  return "<!doctype html>" + copy.outerHTML;
};

port.onMessage.addListener(({ id, js, mute: silent, snapshot: save }) => {
  if (silent) return mute();
  if (save) {
    snapshot().then(
      (result) => port.postMessage({ id, result }),
      (e) => port.postMessage({ id, result: "null", error: String(e) }),
    );
    return;
  }
  const page = window.wrappedJSObject;
  const reply = (data) => port.postMessage(Object.assign({ id }, data));
  const run = (evaluate) => {
    const value = evaluate(js);
    const text = page.JSON.stringify(value);
    return text === undefined ? "null" : text;
  };
  try {
    reply({ result: run((code) => page.eval(code)) });
  } catch (e) {
    // 网页用 <meta> 禁止了 eval 时，改在扩展的环境里执行：读得到页面内容，读不到页面脚本的变量
    if (/Content Security Policy|EvalError|call to eval/.test(String(e))) {
      try {
        const value = window.eval(js);
        reply({ result: value === undefined ? "null" : JSON.stringify(value) });
      } catch (inner) {
        reply({ result: "null", error: String(inner) });
      }
    } else {
      reply({ result: "null", error: String(e) });
    }
  }
});
