# 腕上浏览器

圆屏手表上的浏览器，同时把网页内核借给别的应用用。很多手表系统没有 WebView，也没法安装 WebView 组件，所以自带 GeckoView（Firefox 的内核）。包名 `com.wristweb`，安装包约 90 MB，装好约 260 MB；不用时整个进程退出，不占内存。

## 功能

- 首页左右滑动：收藏、搜索和继续浏览、菜单。列表跟着圆弧缩放，支持表冠。
- 无痕标签页：单独一份登录和缓存，关掉就清除，不留历史，也不会在下次打开时恢复；打不开家里路由器这类内网地址。
- 标签页最多 8 个，只有正在看的那个占内存，其余切回来时恢复到原来的位置。再开新的会关掉最久没看的，关掉的可以恢复。
- 输入网址时从收藏和历史里给出候选，可以粘贴并打开，也可以说出来（语音识别由[腕上AI](https://github.com/lanmuv/wristai) 0.7 以上提供）；系统键盘不好用时，有自带的英文键盘。
- 「完整显示」把网页收进圆里，角落的按钮也点得到；二维码把当前网址交给手机接着看（只有网址，不带登录状态）。
- 选中网页里的文字，或者在菜单里点「问腕上AI」，可以直接让它解释、翻译和总结。
- 网页要上传文件时，可以选手表里的图片和下载过的文件。
- 离线网页：连同样式和图片存成一份 HTML，打开时不联网也不运行脚本。
- 下载在后台继续，离开浏览器也不会断；中断了从断点接着下（要服务器支持）。
- 页内查找、电脑版网页、长按链接和图片、六种搜索引擎、六种主题颜色。
- 设置里的选项点开后再选，不会因为滑动时误触就改掉；表冠的速度和方向可以调。
- 插件：可以装 Firefox 附加组件（uBlock Origin、Dark Reader、沉浸式翻译等），能打开插件的小窗口。
- 在 设置 → 更新 里更新自己，默认从 GitHub 下载，连不上时自动换备用地址；断了可以接着下；有新版时每天最多提示一次。

已知限制：保存离线网页要等它读完才能离开；太大的图片、视频和网页字体不会保存；插件比较占内存，建议只装一两个。

## 安装

在 [Releases](https://github.com/lanmuv/watch-web/releases) 下载，或在腕上阅读、腕上AI 的 设置 → 网页内核 里下载。要求 Android 9 以上。多数圆屏手表是 32 位系统，选 `arm32`；装不上再试 `arm64`。

## 结构

- `kernel/`：内核能力，不知道谁在用。`Engine` 启动 Gecko 和内置扩展，`Page` 是一个网页，`PublicProxy` 是只肯连公网的本机代理。
- `Profile`（`Page.kt`）决定网页用哪份登录数据、受哪些限制：
  - `SCRIPTED`：给腕上阅读执行书源脚本，可读写 Cookie、替换内容、嗅探请求，能访问局域网。
  - `BROWSER`：桌面上的浏览器，数据单独一份。
  - `PRIVATE`：浏览器的无痕标签页，隐私模式。和下面的受限网页走同一条路，所以也只能访问公网，插件也不生效。
  - `GUARDED_*`：网址不可信（AI 给的）时用，隐私模式，只能访问公网，关掉就清除。
- `assets/bridge/`：内置扩展。`page.js` 在网页里执行脚本；`background.js` 按上面的分类处理请求。改了任何一个都要加大 `manifest.json` 里的版本号，否则升级安装后仍在用旧脚本。
- `SCRIPTED` 的网页可能同时开着几个（显示着一个，后台又渲染一个），各有一个编号：第一次请求用请求头带给扩展，扩展据此认出标签页，换内容、嗅探、拦截跳转只对那一个标签生效。请求头在发出前去掉。
- `WebFrame`、`RoundList`、`InputPage`、`Prompts`：圆屏上的网页画面、列表、输入页和网页弹窗，浏览器和 `PageActivity` 共用。
- `WebService`、`PageActivity`、`SheetActivity`、`Protocol`、`Client`：给别的应用用的服务。
- `browser/`：浏览器界面，只用到 `kernel/` 和 `WebFrame`。`BrowserActivity` 底下是网页，上面盖着一层层的列表页，各页的内容在 `Home.kt` 和 `SettingsPages.kt`。

插件对所有普通网页生效，所以 `Plugins` 只在浏览器打开时启用它们，离开就停用，不影响腕上阅读读网页；受限网页在隐私模式里，插件没有权限。

## 给别的应用用

目前是腕上阅读（`io.legado.app.watch.release`）和腕上AI（`com.wristai`）。约定写在 `Protocol.kt`，两边各有一份 `WebEngine.kt`，要一起改；不兼容时加大版本号，并调高它们的 `MIN_VERSION`。

1.2（versionCode 3）起请求里可以多带几项，旧的调用方不带也照常工作：

- `clearCookies`：调用方已经清掉登录的域名。打开网页前先清掉这里的，回 `COOKIES_CLEARED`；没清掉就报错，不带着旧登录打开。
- `scripts`：为 false 时网页自己的脚本不运行。`needBody`：为 false 时点「完成」不取网页源码。
- 答复里的 `cookies`：空字符串是没有 Cookie，不填是没有读到，调用方不能把后者当成退出登录。

1.5（versionCode 6）起，受限网页也能直接给源码：`OPEN` 时 `url` 留空、`html` 放源码，用来显示腕上AI 做的网页。它和受限网址用同一套限制：隐私模式，只能连公网，没有 localStorage。

同样从 1.5 起，`OPEN` 时 `sheet` 为 true 就从底部弹出（`SheetActivity`），盖住对方页面的一部分，用来显示腕上阅读的段评。只看不交回结果，所以没有「完成」。上面空出的高度和底色要和腕上阅读等待时的占位一致。旧版浏览器不认识这一项，照旧整屏打开。

- 服务谁都能绑定，但每条消息都按 `Message.sendingUid` 核对包名和签名证书，名单在 `Client.kt`，对不上的直接丢弃。
- 显示网页的 `PageActivity`、`SheetActivity` 不导出，只能用服务发回的一次性 PendingIntent 打开。
- 调用方按证书指纹核对内核，所以签名密钥不能换。

## 内网拦截

受限网页的请求由扩展全部转到 `PublicProxy`：域名由代理解析和检查，并且只连检查过的那个地址，所以跳转、子请求、WebSocket 和 DNS 重绑定都绕不过去。代理没生效的请求在发出前取消；不走代理的 WebRTC、WebTransport 在 `Engine` 里关掉。改动这部分或升级 GeckoView 后，要用真的内网服务器重新验证。

Gecko 的扩展接口看不到 `contextId`，所以受限网页靠隐私模式识别，浏览器的标签靠第一次请求带的请求头识别（发出前去掉）；恢复标签页时带不了请求头，改为提前告诉扩展网址。

## 构建和发布

在自己的电脑上运行 `./gradlew assembleArm64Release` 即可，没有正式密钥时用 debug 签名。这样的包能当浏览器用，但腕上阅读和腕上AI 会因为签名不同而不认；要一起改的话，把各处的证书指纹换成自己的。

推送到 GitHub 后，[Actions](https://github.com/lanmuv/watch-web/actions) 会跑测试并打出三种架构的安装包。`main` 分支的包还会签名，产物 `signed-*` 能直接安装；签名密钥放在只有 `main` 能用的 `release` 环境里，其他分支和 PR 的包没有签名，装不上。发布和测试用下面的脚本，依赖作者自己的服务器（`~/bsh` 是登录服务器执行命令的包装）：

```sh
scripts/sign.sh                  # 把当前提交的 arm64、arm32 包取到服务器；不是 main 的包在这里签名
scripts/sign.sh X86              # 模拟器用的包（Gecko 144，Mozilla 之后不再提供 x86）
scripts/release.sh "更新说明"    # 发布到对象存储（备用）和 GitHub Release；浏览器自己和两个应用从 web.json 读取更新，优先用 GitHub 的
node --test src/test/bridge/bridge.test.mjs   # 内置扩展的测试，也可以在本机跑
```

版本号在 `web.properties`。发布的顺序：

1. 改版本号，更新这份 README。
2. 推到别的分支，等 GitHub 打好包；用 `scripts/sign.sh X86` 取包，在模拟器上过一遍下面的清单；再用 arm32 包测内网拦截，它的 Gecko 版本比 x86 的新。
3. 合并到 `main` 并推送，等它打好包，运行 `scripts/sign.sh` 和 `scripts/release.sh`。GitHub 那一步失败时单独重跑 `scripts/github-release.sh`。

改动 `kernel/`、`assets/bridge/` 或升级 GeckoView 后要重测：

- 受限网页：直接打开、域名解析、服务器跳转、脚本跳转到内网和 localhost，以及图片、脚本、框架、fetch、WebSocket、Worker 等子请求，内网服务器都不应收到连接。同一个网页在浏览器里要能连上，否则说明测试本身没起作用。
- 腕上阅读：渲染、替换网页、嗅探、拦截跳转、带回 Cookie，以及一个网页开着时再打开另一个（两个网址相同也要各拿各的内容）；书源清掉登录后，下一个网页不能再带着旧登录。
- 腕上AI 做的网页（`html` 不为空）里访问内网同样要被拦住；无痕标签页关掉后，再开一个不能还登录着。
- 其他应用或签名不对的应用调用时要被拒绝。
- 升级安装（不卸载）后再测一遍渲染，确认用的是新脚本。
- 浏览器：强制退出后恢复标签页；下载到一半强制退出，已有的同名文件和别的 `.part` 文件都要还在，再打开能接着下；下载中回到桌面不会断；装上插件再离开，插件要停用。

## 许可证

[GPL-3.0](LICENSE)。网页内核的代码最初写在 [腕上阅读](https://github.com/lanmuv/legado-watch) 里。安装包内含 Mozilla 的 [GeckoView](https://mozilla.github.io/geckoview/)（MPL-2.0），未作修改。图标来自 [Material Symbols](https://github.com/google/material-design-icons)（Apache-2.0）。
