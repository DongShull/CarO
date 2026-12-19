# CarO 官方网站

纯静态站点（HTML + CSS + 原生 JS），无构建依赖，所有资源使用相对路径，可部署到任意静态托管。

## 本地预览

```sh
cd website
python3 -m http.server 8080
```

然后打开 `http://localhost:8080`。

## 当前线上部署

- 线上地址：<https://dongshull.github.io/CarO/>
- 部署方式：GitHub Pages（legacy 源），发布分支为 `gh-pages`，站点文件位于该分支根目录（含 `.nojekyll`）。
- 当前仓库 token 没有 `workflow` 权限，因此未启用 GitHub Actions 自动部署；后续更新 `website/` 后，需要把站点同步到 `gh-pages` 分支并推送，GitHub Pages 会自动重建。

同步更新示例（在仓库根目录执行，注意先确认 `gh-pages` 分支可覆盖）：

```sh
# 1. 在临时目录检出 gh-pages
git worktree add --detach /tmp/caro-pages origin/gh-pages
# 2. 用 main 的 website/ 覆盖站点文件（不发布 README.md）
rm -rf /tmp/caro-pages/assets
cp -a website/index.html website/styles.css website/app.js /tmp/caro-pages/
cp -a website/assets /tmp/caro-pages/
touch /tmp/caro-pages/.nojekyll
# 3. 提交并推送
git -C /tmp/caro-pages add -A
git -C /tmp/caro-pages commit -m "deploy: 更新 CarO 官方网站"
git -C /tmp/caro-pages push origin HEAD:gh-pages
# 4. 清理临时工作树
git worktree remove /tmp/caro-pages
```

### 可选：切换为 GitHub Actions 自动部署

如果后续给 token 增加 `workflow` 权限，可新增仅发布 `website/` 的 workflow（`actions/upload-pages-artifact` 的 `path: website` + `actions/deploy-pages`），并在 **Settings → Pages** 将 Source 改为 **GitHub Actions**。这样推送 `main` 后会自动上线。

### 备选托管

- **Cloudflare Pages**：连接 GitHub 仓库，Build command 留空，Output directory 填 `website`。
- **Gitee Pages / 自有服务器**：将 `website/` 作为纯静态目录直接托管；Gitee Pages 可能受实名、审核与功能限制。

## 维护说明

- `index.html`：页面结构与文案
- `styles.css`：视觉样式、深浅主题与响应式布局
- `app.js`：主题切换、移动端导航、滚动入场动效
- `assets/`：与 APK 一致的品牌图标资源

发布前请确认下载链接、版本号说明与仓库实际 Release 保持一致；本页不硬编码具体版本号，统一指向 Releases 最新页。
