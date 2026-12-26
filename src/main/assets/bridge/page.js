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
const MAX_BYTES = 15e6; // 原图超过这么大就不要了，解码要占几倍的内存
const MAX_WIDTH = 800;
const MAX_HEIGHT = 12000;
const MAX_PIXELS = 4e6;
const download = async (url) => {
  const abort = new AbortController();
  const timer = setTimeout(() => abort.abort(), 8000);
  try {
    const response = await fetch(url, { signal: abort.signal, credentials: "include" });
    if (!response.ok) throw new Error(String(response.status));
    if (Number(response.headers.get("content-length")) > MAX_BYTES) throw new Error("too large");
    const blob = await response.blob();
    if (blob.size > MAX_BYTES) throw new Error("too large");
    return blob;
  } finally {
    clearTimeout(timer);
  }
};
/** 缩到放得下的大小：宽、高和总像素都有上限，长图只按宽度缩会占很多内存 */
const fit = (width, height) => {
  const scale = Math.min(1, MAX_WIDTH / width, MAX_HEIGHT / height, Math.sqrt(MAX_PIXELS / (width * height)));
  return [Math.max(1, Math.floor(width * scale)), Math.max(1, Math.floor(height * scale))];
};
/** [size] 是网页里已经知道的原图宽高，有的话解码时直接缩小 */
const shrink = async (blob, size) => {
  if (blob.type.includes("svg")) {
    return new Promise((done, fail) => {
      const reader = new FileReader();
      reader.onload = () => done(reader.result);
      reader.onerror = fail;
      reader.readAsDataURL(blob);
    });
  }
  const known = size && size[0] > 0 && size[1] > 0 ? fit(...size) : null;
  const bitmap = await (known
    ? createImageBitmap(blob, { resizeWidth: known[0], resizeHeight: known[1], resizeQuality: "medium" })
    : createImageBitmap(blob));
  const canvas = document.createElement("canvas");
  [canvas.width, canvas.height] = known || fit(bitmap.width, bitmap.height);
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
  // 同一张图常常用很多次，只取一次；放不下的不留着占内存
  const ready = new Map();
  const load = (url, from) => {
    if (!ready.has(url)) {
      ready.set(url, download(url)
        .then((blob) => shrink(blob, [from.naturalWidth, from.naturalHeight]))
        .then((data) => (used + data.length > MAX_IMAGES ? null : data), () => null));
    }
    return ready.get(url);
  };
  const worker = async () => {
    while (next < images.length) {
      const i = next++;
      const from = originals[i];
      const url = from.currentSrc || from.dataset.src || from.src;
      for (const name of ["src", "srcset", "sizes", "loading"]) images[i].removeAttribute(name);
      // 剩下的地方连小图标都放不下，就不用再下载了
      if (!url || MAX_IMAGES - used < 1000) continue;
      const data = await load(url, from);
      // 取不到或者放不下的空着，后面小一点的还能放
      if (!data || used + data.length > MAX_IMAGES) continue;
      used += data.length;
      images[i].setAttribute("src", data);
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

/** 脚本本身写错了，再试多少次都一样。运行时抛出的语法错误（如 JSON.parse 空内容）不算，网页填好内容后可能就好了 */
const broken = (compile) => {
  try {
    compile();
    return false;
  } catch (e) {
    return e.name === "SyntaxError";
  }
};

port.onMessage.addListener(({ id, js, mute: silent, page: owner, snapshot: save }) => {
  if (owner) browser.runtime.sendMessage({ page: owner }).catch(() => {});
  if (silent) mute();
  if (id === undefined) return;
  if (save) {
    snapshot().then(
      (result) => port.postMessage({ id, result }),
      (e) => port.postMessage({ id, result: "null", error: String(e) }),
    );
    return;
  }
  const page = window.wrappedJSObject;
  const reply = (data) => port.postMessage(Object.assign({ id }, data));
  try {
    const text = page.JSON.stringify(page.eval(js));
    reply({ result: text === undefined ? "null" : text });
  } catch (e) {
    // 网页用 <meta> 禁止了 eval 时，改在扩展的环境里执行：读得到页面内容，读不到页面脚本的变量
    if (/Content Security Policy|EvalError|call to eval/.test(String(e))) {
      try {
        const value = window.eval(js);
        reply({ result: value === undefined ? "null" : JSON.stringify(value) });
      } catch (inner) {
        reply({ result: "null", error: String(inner), fatal: inner.name === "SyntaxError" && broken(() => window.Function(js)) });
      }
    } else {
      reply({ result: "null", error: String(e), fatal: e.name === "SyntaxError" && broken(() => page.Function(js)) });
    }
  }
});
