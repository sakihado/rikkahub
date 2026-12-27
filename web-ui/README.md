# RikkaHub Web

这是 RikkaHub 内嵌 Web 服务的浏览器客户端。React Router 以 SPA 模式构建，生产环境由应用的 Ktor 服务提供静态资源和 API，无需另部署 Node 渲染服务器。

## 本地开发

在 `web-ui/` 下使用 pnpm，具体脚本和依赖以 [package.json](package.json) 为准。

```sh
pnpm install --frozen-lockfile
pnpm run dev
```

开发页面地址以 Vite 输出为准。`/api` 默认代理至 `http://localhost:8080`，见 [vite.config.ts](vite.config.ts)。先确认开发环境能连到已启用的 RikkaHub Web 服务；只启动前端不提供真实会话数据。不要把访问凭据写入源码或日志。

## 检查与构建

- `pnpm run typecheck`：生成路由类型、运行 TypeScript 检查和会话流回归，不复制静态站点。
- `pnpm run fmt:check`：只检查格式。`fmt` 和 `lint` 脚本会修改文件，先确认范围。
- `pnpm run build`：构建 `build/client/`，随后 [copy.ts](copy.ts) 清理并替换 `../web/src/main/resources/static/`。不要在产物目录手改源码，也不要把打包当成普通类型检查。

数据契约、事件流、草稿和修改入口见[开发指南](CLAUDE.md)，全项目验证与交付见[检查与交付](../tools/FAST_CHECK.md)。
