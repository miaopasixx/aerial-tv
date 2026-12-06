# Aerial Play：脱离 TVBox 的独立播放器

一个只做「搜片 → 详情 → 选集 → 播放」的电视 App，自己的包名 `app.orchard.tv.player`，
和 Aerial 互不依赖。装上它就不需要 TVBox 了。

## 为什么能不要 TVBox

TVBox 在这条链路上本来只提供三件事：搜索、播放器、把链接塞进播放器。前两件我们此前已经自己做了
（`ShowProbe` 搜 29 个直连采集站，Media3 早就在依赖里只拿去播壁纸），所以独立包只是补上第三件：
一个播放页。

真正被丢掉的是 TVBox 的 spider 引擎——146 个站里有 113 个走 jar 爬虫，不给标准 m3u8，判不了
「会不会卡」。**清单上看起来有源、播起来转圈，大半来自这批站。** 播放器只保留能验速的直连 JSON 源，
于是也不需要 jar 引擎、WebView、解析接口。

| | TVBox + Aerial | Aerial Play |
|---|---|---|
| 安装包 | 15 MB + 5–30 MB | 6.9 MB（debug，release 会更小） |
| 运行时加载 | spider jar / JS 引擎、WebView | 只有 JSON + HLS |
| 搜索到播放 | 桌面 → TVBox → 搜索 → 详情 → 播放 | 搜索 → 详情 → 选集 → 播放 |

## 使用路径

```
搜索页  输入片名 → 同时问 29 个直连源 → 按片名合并成卡片（不测速）
   ↓ 点卡片
详情页  简介 + 年份/地区/类型 + 主演/导演 + 源列表 + 选集网格
   ↓ 点某一集
播放页  ExoPlayer，地址是本地 http://127.0.0.1:9990/hls/…
```

**搜索不测速。** `ac=detail&wd=` 一次就返回整条记录（片名/年份/简介/全集地址），
每站几百 KB、几秒出结果。速度留到详情页按需验，而且验到一个「不会卡」就停——
用户要的是一个能看完的地址，不是把 29 个源都跑一遍。

**中文输入不依赖系统输入法。** 电视上不一定装中文 IME（模拟器里就是 AOSP 英文键盘），
而搜中文片名是这个 App 的主路径。点搜索框弹的是自带的遥控器面板：按字母拼出音节 →
候选行出同音字（按常用度）→ 选字上屏，剩下的字母继续拼。`zhuni` 会切成 `zhu`+`ni`，
候选出「祝」，上屏后剩 `ni`，再选「你」。长按搜索框则改走系统输入法，
真机上装了中文 IME 的话可以用。

词库是构建时生成的 `assets/pinyin.json`（45 KB）：GB2312 全部 6763 字，每字只取**第一读音**
（`heteronym=True` 会带进古音误读，比如把「兄」标成 kuang），同音字按「出现在 pypinyin
词词典的多少个词里」排常用度。重新生成：`python tools/gen_pinyin.py`。

**同名不同片靠摊开，不靠合并。** 同一个片名在不同站可能集数、年份都不一样。
`Shows.group` 只按去标点的片名归并，但每条 `Hit` 都留在详情页：源列表按集数排，
「这家 23 集、那家 17 集」一眼看得出来，点「按好不好播」再按判定重排。

## 结构

```
player/            这个包（界面 + Media3 播放页）
  player/Shows.kt        合并模型 + 内存缓存（按 key 取详情，不塞 Intent）
  player/MacCms.kt 在 content 里，见下
content/           和 Aerial 共用的取流层（一个 library 模块，代码只有一份）
  system/ConfigServer.kt   本地 HLS 转发：改写播放列表、分片与密钥都从 127.0.0.1 过
  system/HlsArbiter.kt     会话/多上游/按时间轴换算/加密流/预取
  system/DiscCache.kt      磁盘滑窗缓存（80 MB 封顶，队首淘汰）
  system/MacCms.kt         搜索客户端：ac=detail 拿元数据，不测速
  system/StreamVerdict.kt  供需比三点采样，判「会不会卡」
  system/ShowProbe.kt      并发搜所有直连采集站（Aerial 的测速面板还在用）
  system/SourceCatalog.kt  站点清单：优先读 TVBox 的配置，没有就读自带的 assets/sites.json
  system/SpeedProbe.kt     第一轮速度初筛
  system/EpisodeSource.kt  从某个站取这一部的分集列表
app/               Aerial 桌面本体，依赖 content
```

播放路径：

```
ExoPlayer → http://127.0.0.1:9990/hls/index.m3u8?u=…&n=…&i=…
              ↓ ConfigServer
            HlsArbiter（会话、分片、密钥都从这里出）
              ├─ 命中 DiscCache → 直接读盘，不走网络
              └─ 未命中 → 源站 m3u8 / 分片 / key.key → 落盘 + 后台预取后面 6 片
```

端口：Aerial 用 9998，Aerial Play 用 9990——两个包可以同时装，不抢 Socket。

## 缓存与预取

`DiscCache` 是「滑窗」而不是「整集缓存」：一集 60 分钟、两三千个分片，整集能吃掉几十 GB。
只记播放器已经走到哪，字节封顶 80 MB、队首淘汰——顺序播放时队首正好是播完的，
回退（往回拖进度条）也还热着。缓存键是分片的绝对地址，跨源、跨会话通用。

预取在每次取片成功后启动，后台拉后面 6 片（约 20–30 秒）。**加密流不预取**：
`#EXT-X-KEY` 的密钥和分片绑在一起，预取时若发生换源，解出来是花屏。
所以加密流只享受「同一源重播走缓存」，不享受预取。

## 坑（都在模拟器上踩到过）

1. **分片地址不能写死 9998**。`HlsArbiter.playlist()` 生成的是给播放器看的绝对地址，
   换个端口就得跟着换，否则播放器去敲 Aerial 的端口，那边没有这个会话，一律 502。
   现在由 `ConfigServer.start()` 把 `HlsArbiter.host` 设成自己的端口。
2. **AES-128 必须带 `#EXT-X-KEY`**。这批采集站大量用 `METHOD=AES-128` 加密分片；
   仲裁器生成的播放列表若不转发密钥行，播放器拿到的是密文，报
   `ParserException: Cannot find sync byte. Most likely not a Transport Stream`。
   现在密钥 URI 会被改写成 `/hls/seg?u=…` 从本地过。代价：**加密流不中途换源**——
   密钥和分片绑定，换源后密钥对不上，宁可如实报错也不做假的切换。
3. **`ConfigServer.start()` 里 `HlsArbiter.app` 必须在 `app` 赋值之后再注入**。
   写反了就是 `app == null`，一集播完一片也存不下来，日志里只会看到写盘失败。
4. **`DiscCache` 的根目录只在有 context 的地方建**。`get()` 没有 context 不能建目录，
   没初始化时必须返回 null 让调用方走网络，不能拼一个 `/dev/null/xxx.ts` 的地址去写。
5. **文件是 CRLF，`edit` 工具常匹配失败**；补丁类改动写 `.py` 再执行，别用 shell heredoc
   （`\n`、`\"` 会被吞）。

## 构建与安装

```bash
cd aerial-tv
./gradlew :player:assembleDebug :app:assembleStandardDebug
adb install -r player/build/outputs/apk/debug/player-debug.apk
```

模拟器验证见 `.agents/skills/aerial-build-verify`。遥控器打中文没法用 `adb input text`，
所以搜索框支持一个测试入口：

```bash
adb shell am start -n app.orchard.tv.player/.HomeActivity -e q 狂飙
```

## 搜索结果为什么是一行两个

竖排大卡片在 1080 的电视上只放得下一张半，下半屏全是黑的，看起来像「结果没加载出来」。
所以结果页是 `GridLayoutManager(this, 2)`：海报缩到 60×80dp、字号缩一档，
两行共四部片能一屏看全。

代价是卡片只有一半宽，元信息会被省略号截断——这是刻意的：片名和「几个源」是选片时
真正要看的，完整元信息在详情页。

## 详情页的列表为什么是 LinearLayout 而不是 RecyclerView

源列表和剧集表都放在 `ScrollView` 里。RecyclerView 一旦被套在 ScrollView 内，
外层给的是 `AT_MOST` 高度，它只能量到一行，于是「7 个源」只画得出 1 个；
而且嵌套滚动在遥控器上是焦点陷阱（按方向键不知道自己在滚谁）。

改成手动 `addView` 之后：高度量得准、焦点顺序可控、列表几十到几百个纯文本视图也不需要回收。
源行、剧集格子都是 `generateViewId()` 过的，因为遥控器的上下键靠 `nextFocusUpId/DownId` 串起来。

## 验速：只测你正在看的那个源

早先的版本把所有源排队测一遍，一个源要几十次下载（实测模拟器上一个源 26–32 秒），
满屏「未验」停着不动——看起来就是验速没触发。现在：

- 打开详情页只先测**当前选中的源**（用户最可能点它）；
- 其余源在**焦点移到它上面时**才测，测过不重复；
- 单个源 20 秒时间预算，到点用手上已有的采样点出结论，卡死的源不会拖住整页。

`StreamVerdict.check` 因此多了 `budgetMs`：它**不是**靠协程取消实现的，
HTTP 是阻塞调用，取消要等当前那次下载结束；改成在每个采样点之间自己看表，
最多超出一个采样点的时间。

## 记忆

- `History`：搜过的词存 SharedPreferences（JSON 数组，最多 12 条）。搜索页下面一排 chip，
  点一下重搜，**长按删除**单个，右上「清空」全清。
- `Progress`：每集看到哪儿。退出、切下一集、回详情页都会落盘；
  结果卡片显示「看到第 N 集」，详情页显示「继续看第 N 集 · 12:34」，点一下从那儿接着播。
  位置太靠前（<5 秒）或已到片尾 3 秒内按「没看过」处理，免得每次都从片头广告续播。

## 海报

`Poster` 自己实现了下载 → 降采样 → 贴图的流程，没引 Coil/Glide（省 1 MB 装机体积）。
要点是**防错位**：列表回收复用时，先到的旧图不能贴到新行上，所以每次 bind 把 url 写进
`view.tag`，下载完先核对 tag 再贴。

### 图片圆角不能靠 XML

XML 的 `android:clipToOutline` 是 **API 31** 才有的属性，电视普遍是 Android 9，属性被
静默忽略 —— 结果剧照四角是直角、卡片是圆角，角上各漏一块白的，一看就外行。
（同名的 Kotlin 方法 `View.clipToOutline = true` 从 API 21 就有，差别只在这。）

所以 `Poster.bind()` 第一件事就是 `view.clipRound(cornerPx)`（见 `RoundedClip.kt`），
所有海报都走这一个口，不会再漏。半径不是到处抄 8dp：

| 位置 | 半径 | 原因 |
| --- | --- | --- |
| 货架、频道墙（`row_poster`） | `r_card - 3dp` | `posterFrame` 有 3dp 内边距，图要跟着小一圈，否则角的缝隙宽窄不齐 |
| 搜索结果（`row_show`）、详情页大图 | `r_card` | 图直接贴边，和底板同一档 |
| 首页 Hero | `r_lg` | 图贴着 `heroCard` 的边，和卡片同档才对得上 |
| 最近在看/追剧小图（40dp 宽） | 6dp | 8dp 在 40dp 宽上占五分之一，过圆 |

`row_poster` 里那层底部渐隐（`posterScrim`）也要一起裁，否则方形黑角又盖回圆的图上。
`heroCard` 的底是 layer-list，拿不到圆角 outline，所以它自己也要 `clipRound(r_lg)`。

## 返回键：先把焦点交回顶部导航栏

首页（精选）按返回不是直接退出，而是：滚回顶部 + 焦点落到当前页签上；焦点已经在
导航栏里时再按一次才退出。频道页按返回先回「精选」，搜索结果页按返回先回「精选」，
搜索进行中按返回先停搜索，输入法开着按返回先收键盘。这五条顺序在
`HomeActivity.onBackPressed()` 里，改动时别把顺序调乱。

## 焦点放大被容器边界切掉（UI 边界问题）

选中靠整卡放大（货架 1.06、频道墙 1.05、搜索行 1.04），放大后的边缘会比布局尺寸
越出容器几像素。系统裁切只有一种模式——`clipChildren`：

- 全裁 → 第一列卡片的描边被切平（正是这一堆「UI 边界」问题的来源）；
- 全不裁 → 向下滚动的内容会画到顶部导航栏上。

**并且靠 padding 是不行的**：`clipChildren=true` 的容器按自己的**内容盒**裁，
给容器加 padding 只会让内容跟着内缩，放大后的边缘照样被削。负 margin 配同额 padding
（`focus_gutter`）同样无效，实测左描边仍然从 x=96 才开始。

现在的分工：

- `tabContentRoot` 用 `VerticalClipFrameLayout`（只裁上下、横向放开 4 个屏宽），
  纵向滚动盖不到导航栏，横向放大也画得出来；
- `featuredContainer`（ScrollView）一律 `clipChildren=false`；
- 列表（频道网格、搜索结果）**各自套一层** `VerticalClipFrameLayout`：
  RecyclerView 自己 `clipChildren=false` 才能让首列卡片的描边溢出，但这样它的内容
  滚动时会画到上面的筛选 chip / 搜索框上——所以纵向裁切必须是它的直接父层；
- 横向货架用 `FocusRowScrollView`：裁切区左右各放宽 5dp，既能挡住滚出视口的卡片，
  又让最左那张的描边完整。滚出视口时最多多露一条 10px 的边，肉眼看不出来。

改这几处之前先量像素：`screencap` 后在左边 `x=84..98` 数一遍白点，聚焦卡片的描边
应当在 `x≈88` 就出现（内容左边界 96 减掉放大溢出），而不是从 96 才开始。

## 焦点落不到第一张卡：触摸模式

`View.requestFocus()` 在触摸模式下会被拒（这些卡片不是 `focusableInTouchMode`），
于是焦点停在搜索框上，按「下」也进不了结果。模拟器里只要用 `input swipe` 点过屏幕，
就一直在触摸模式。兜底用 `requestFocusFromTouch()`——它会先退出触摸模式再要焦点。

## 搜索：一个站不止一条，而且要边问边出

- **一个站可能有好几条命中。** 同一部综艺经常是「第一季/第二季/特别篇」各占一条，
  只留匹配分最高的那条，搜「现在就出发」就永远搜不到「现在就出发第三季」。
  现在每站最多留 8 条（`MacCms.MAX_PER_SITE`），再按片名合并。
- **边问边显示。** `MacCms.search` 每问完一个站就回调一批（`onHits`），
  界面立刻合并、立刻显示，状态行写「已显示 N 部 · 共 M 条 · 已问 x/29 站」。
  用户在第一眼就能点进去，不用等 29 个站。
- **整表刷新会吃掉焦点。** 每批都 `notifyDataSetChanged`，正在看的那张卡的视图被回收，
  焦点就掉到布局最上面的「清空」上。所以刷新前记下当前卡片的 key（`itemView.tag`），
  画完再放回去（`submitShows`）。

## 输入：优先用电视自带的中文输入法

搜中文片名是这个 App 的主路径，但**自带的面板不该是默认**：小米电视自带的搜狗 TV 输入法
有联想、有词库，比「一个字母一个字母选」成熟得多。所以点搜索框时先问一句
`InputMethodManager.enabledInputMethodList`：有中文子类型（`subtype.locale` 以 `zh` 开头）
就用系统输入法，没有（模拟器里就是 AOSP 英文键盘）才退回自带的遥控器面板。
长按搜索框永远走系统输入法。

## 详情页的焦点流

进页面焦点停在**源**上（先选用哪家）；点一个源之后焦点直接落到**第一集**
（`pickSource(hit, jumpToEpisodes = true)`），想换源就从剧集第一排往回按一下——
`linkEpisodesToSource()` 把选中行的「下」指向第一集、第一排的「上」指回选中行。

## 播放页：倍速与进度条步长

- **倍速**：右上角一个「1.0x」小牌子，OK 循环 1.0→1.25→1.5→2.0→0.75→0.5，长按回 1.0。
  走 `ExoPlayer.setPlaybackSpeed`。
- **进度条步长**：Media3 的 `DefaultTimeBar` 默认「按一次方向键 = 时长 ÷ 20」，
  46 分钟的片子一下就是 2 分多钟。`PlayerActivity.tuneSeekStep()` 找到控制条里的
  `DefaultTimeBar` 调 `setKeyTimeIncrement(10_000)`，钉成一下 10 秒，按住连着装。

## 中文输入面板的两个坑

- **动态键必须有真 id**。`nextFocusUpId/LeftId` 这些要引用动态创建的 TextView，
  而 `new TextView()` 的 id 默认是 `-1`（`View.NO_ID`），设了等于没设，焦点会退回系统的
  几何查找——行一对齐就乱跳。用 `View.generateViewId()`。
- **候选行空了不能抢焦点**。曾经写成「候选空了就 `requestFocus()` 回左上角」，
  结果用户每按一个字母键（此时还没拼出音节，候选本来就是空的）焦点都被拉回 q，
  后面所有导航全乱。只有焦点真的丢了（`currentFocus == null`）才回键盘；
  选完字后候选空了则把焦点交回键盘，让用户接着拼。

验证脚本：`bash aerial-tv/tools/kb_smoke.sh`（先装 APK、点搜索框打开面板，
它会用遥控器按键拼出「狂飙」并按搜索）。

## 还没做的

- 播放中实时显示供需比（现在只在详情页验速时给出结论）
- 片库分类浏览（现在只能搜片名）
- 长按源行手动指定「就用这个源」（现在换源靠点一下，播的时候由仲裁器自动补其他源）

## 货架编排：一个片只在一架，赛事回放不许进精选

三件事都在 `CatalogPool.buildFeatured` 里，改动时一起看：

1. **一个片只出现在一个货架**。先定「近期热播」（共识前 16），把它们记进 `taken`，
   各频道再按 `takeFresh()` 过滤。各频道候选要留 40 条余量，只留 16 条会被去重吃空，
   后面的架只剩十来张，补都补不回来。
2. **赛事回放直接丢在入口**。某直播站会把「12月4日26-27赛季NBA常规赛爵士vs开拓者」
   当影视条目塞进分类，一个源就能刷满整页；队名差异在卡片里被截断，肉眼看全是重复。
   `isDirtyHit()` 用 `isEventTitle()`（片名以「N月N日」开头）把它们丢掉，共识、分类页、
   搜索都不再出现；`collapseLookalikes()` 再兜一层底。
3. **改了规则就加 `FEATURED_CACHE_VERSION`**。首页有 15 分钟 SWR 缓存，不加版本号的话
   用户看到的是修之前那批重复条目，会以为没改。

## 返回详情页要回到原来那张卡

卡片 id 是每次 inflate 生成的，存不住。所以 `row_poster` 卡片在 `inflate` 后
`setTag(R.id.tag_card_key, item.key)`（Hero 挂 `"hero"`，最近在看/追剧挂 `recent:` / `fav:`），
`onPause` 记当前焦点的 key 和 `featuredContainer.scrollY`，`onResume` 与货架重建后按 key
反查卡片、恢复滚动再 `requestFocus()`。找不到就退到 Hero 主按钮，不要弹回顶部。

## 顶部页签：焦点经过不切页

焦点落在页签上只换高亮，按确定才切页（`setupTopNav`）。以前是「悬停即切」，
从搜索页往左回精选会路过电视剧、电影，页面跟着闪两下，看着像遥控器连击。
`DPAD_DOWN` 仍然直接进当前页签的内容区。

## 搜索历史里的半截词

手机输入口（`PhoneInput`）每收到一个词就 `search()`，所以历史会留下「狂」「狂飙」这种
边打边搜的中间态。`History.add()` 里让新词吃掉自己的前缀即可，不做模糊匹配——
「三体」和「三体 2」是不同的片，不能互相覆盖。
