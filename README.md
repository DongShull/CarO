# CarO 官方网站

本分支 `website` 是 CarO 官方网站的唯一源码与发布分支；`main` 分支只保留 Android 项目代码。

纯静态站点（HTML + CSS + 原生 JS），无构建依赖，所有资源使用相对路径；页面不发起任何第三方请求（不加载外部字体、脚本或统计）。

## 本地预览

在 `website` 分支根目录执行：

```sh
python3 -m http.server 8080
```

然后打开 <http://localhost:8080>。

## 当前线上部署

- 线上地址：<https://dongshull.github.io/CarO/>
- 部署方式：GitHub Pages（legacy 源），发布分支为 `website`，站点文件位于该分支根目录（`/`，包含 `.nojekyll`）
- 更新流程：直接修改并推送 `website` 分支，GitHub Pages 会自动重新构建
- 不再使用 `gh-pages` 分支，也不需要把网站文件同步到 `main`

## 维护说明

- `index.html`：页面结构、文案与内联 SVG 图标（`<symbol>` 雪碧图在 `<body>` 开头）
- `styles.css`：设计令牌（`--bg` / `--text` / `--accent` 等，深浅主题各一组）、各区块样式、动效与响应式；文件按区块分段注释
- `app.js`：主题切换、页头滚动状态与导航高亮、移动端菜单、滚动入场、首屏车机示意动效、连接方式切换、协议选择、复制构建命令
- `assets/`：与 APK 一致的品牌图标（`logo.svg` / `logo-mark.svg` / `favicon.svg`），以及链接分享封面 `og-cover.png`（1200×630）

约定：

- 深色为默认主题，`html[data-theme="light"]` 覆盖为浅色；页面自身的车机示意图通过 `.device` 上的 `--app-*` 变量取色。
- 首屏文案中的品牌蓝、强调色统一走 `--accent*` 变量，不写死颜色。
- 所有动效都在 `prefers-reduced-motion: reduce` 下关闭；禁用 JavaScript 时内容仍完整可见，仅失去切换与入场效果。
- 首屏的车机界面、协议卡片里的日志与按键映射均为示意，不对应具体版本。

发布前请确认下载链接、版本号说明与仓库实际 Release 保持一致；本页不硬编码具体版本号，统一指向 Releases 最新页。
