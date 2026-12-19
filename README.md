# CarO 官方网站

本分支 `website` 是 CarO 官方网站的唯一源码与发布分支；`main` 分支只保留 Android 项目代码。

纯静态站点（HTML + CSS + 原生 JS），无构建依赖，所有资源使用相对路径。

## 本地预览

在 `website` 分支根目录执行：

```sh
python3 -m http.server 8080
```

然后打开 `http://localhost:8080`。

## 当前线上部署

- 线上地址：<https://dongshull.github.io/CarO/>
- 部署方式：GitHub Pages（legacy 源），发布分支为 `website`，站点文件位于该分支根目录（`/`，包含 `.nojekyll`）
- 更新流程：直接修改并推送 `website` 分支，GitHub Pages 会自动重新构建
- 不再使用 `gh-pages` 分支，也不需要把网站文件同步到 `main`

## 维护说明

- `index.html`：页面结构与文案
- `styles.css`：视觉样式、深浅主题与响应式布局
- `app.js`：主题切换、移动端导航、滚动入场动效
- `assets/`：与 APK 一致的品牌图标资源

发布前请确认下载链接、版本号说明与仓库实际 Release 保持一致；本页不硬编码具体版本号，统一指向 Releases 最新页。
