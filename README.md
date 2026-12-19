# CarO 官方网站

纯静态站点（HTML + CSS + 原生 JS），无构建依赖，所有资源使用相对路径，可部署到任意静态托管。

## 本地预览

```sh
cd website
python3 -m http.server 8080
```

然后打开 `http://localhost:8080`。

## 推荐部署方式

### 方案一：GitHub Pages（推荐）

项目已托管在 GitHub，使用 GitHub Pages 最省心，HTTPS 与自定义域名都支持：

1. 仓库 **Settings → Pages → Build and deployment** 将 Source 设为 **GitHub Actions**。
2. 新增一个仅部署 `website/` 目录的 workflow（使用 `actions/upload-pages-artifact` 指定 `path: website`，再用 `actions/deploy-pages` 发布）。
3. 推送到 `main` 后自动发布，默认地址通常为 `https://dongshull.github.io/CarO/`。
4. 如需自定义域名，在 Pages 设置中填写域名，并在 `website/` 下增加 `CNAME` 文件。

### 方案二：Cloudflare Pages

适合需要更好国内可达性或独立域名的场景：连接 GitHub 仓库，Build command 留空，Output directory 填 `website`。

### 方案三：Gitee Pages / 自有服务器

可将 `website/` 目录直接放到任意静态 Web 服务器或对象存储/CDN。Gitee Pages 可能受实名、审核与功能限制，按需选择。

## 维护说明

- `index.html`：页面结构与文案
- `styles.css`：视觉样式、深浅主题与响应式布局
- `app.js`：主题切换、移动端导航、滚动入场动效
- `assets/`：与 APK 一致的品牌图标资源

发布前请确认下载链接、版本号说明与仓库实际 Release 保持一致；本页不硬编码具体版本号，统一指向 Releases 最新页。
