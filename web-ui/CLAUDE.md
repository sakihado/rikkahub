# RikkaHub · Web 前端开发

`AGENTS.md` 指向本文件。沿用[仓库协作约定](../AGENTS.md)；本文只写 Web 特有的行为和入口。先看[运行与构建](README.md)，改交互可参考[试用场景](../docs/references/frontend-interaction.md)。

## 先找数据的决定者

- 浏览器是获准的会话入口，不是独立的执行内核。职责见[整体架构](../docs/architecture.md)。服务端路由和 DTO 主要在 `app/src/main/java/me/rerere/rikkahub/web/`，不是静态资源目录 `web/`。下文 `app/` 指 `web-ui/app/`。
- `app/types/settings.ts` 对应 `WebSettingsDto.kt` 的白名单投影，不是 Android 的完整 `Settings`，更不是可原样回写的对象。模型目录也用于解析已停用渠道的历史名称；列表里有某项不表示当前可以使用。
- `WebDto.kt` 的 `webConfig` 表示会话选择，`webOptions` 表示允许暴露的能力。`app/hooks/use-current-model.ts` 对新草稿也等握手返回会话选择，共用输入框的能力查询。不要从预设或全局模型猜测选择，或在浏览器重新实现供应商策略。仅提交本次要改的字段。
- 修改前后端共享类型时同步核对 Kotlin DTO 与 `app/types/`，从路由到实际消费者检查空值、枚举、类型守卫和序列化，运行两端相关检查。前端局部状态不要混进接口类型。不能为复用 Android 界面直接透传设置、凭据、宿主能力或未获准的协议内部状态。

## 两条事件流

| 用途 | 入口 | 约束 |
| --- | --- | --- |
| 设置、目录失效、文件夹更新 | `GET /api/events`；`EventsRoutes.kt` ↔ `app/services/events.ts` | 按事件名复用连接。`app/root.tsx` 调一次 `useSettingsSubscription`，列表见 `app/hooks/use-conversation-list.ts`。不要为每个控件单开连接。 |
| 当前会话 | `GET /api/conversations/{id}/stream`；`ConversationStreamRoute.kt` ↔ `app/services/conversation-stream.ts` | 以 `snapshot` 建基线，不再并发用详情 GET 覆盖同一状态。进入另一会话时释放旧订阅和重连定时器。 |

`node_commit` 只接在匹配的实例和提交序列上；`message_preview` 是可丢弃的显示层。按帧同步归约，不能假设一次 React 渲染只有一帧。断线、缺帧、实例更换或目标无效时丢弃过期预览并重建基线，不重发消息或审批。`displayNodes` 仅用于时间线，导出和业务操作不能把预览当提交。注意配置变化可以没有正文增量：`reply_action` 只刷新同一实例和版本上的操作提示；原渠道失效、账号退出或其他入口重选同一条目时，公开字段可能不变，`options_changed` 只让同一实例和版本的观察者重新查询 `/options`。两种提示都不改历史，不能用逐帧刷新代替。审批和继续指向 `replyMessageId`，不能假设最后一行就是目标，见[换模与接手](../docs/mechanisms/provider.md#中断后由谁继续)。

## 草稿、发送与历史操作

- `/` 和 `/c/:id` 复用 `app/routes/conversations.tsx`。看 `useConversationDetail` 和 `useDraftInputController`。新草稿有独立身份，不以预设 ID 共用一份内容。草稿握手已确定新建条件；首次提交不再传一次当前筛选值。
- 普通发送走 `POST /api/conversations/{id}/messages`。`options.nextSearch` / `runningSearch` 是下轮和本轮的实际提供方式；`KEEP_FUNCTIONS` 时，单独的「仅搜索发送此条」才随该次请求带 `searchOnly: true`，不写会话配置或共享草稿，不套用到编辑或停止。请求成功后用 `clearDraft(draftKey, sent)` 仅清理发送时那一版，不等回复结束，也不清掉等待回执期间新打的内容。迟到的回执不应拉回已经离开的页面。历史编辑使用独立草稿，保留原附件与新增附件的区别。`restoreWebParts` 按原位置和公开字段核对保留的附件，不能用展示副本覆盖原件或通过编辑文字取消省略。
- 一个节点有多个候选。区分切换候选、编辑、重新生成和另开分叉，见[会话与配置](../docs/mechanisms/conversation.md)。审批、维护确认等操作使用服务端给出的目标与版本；等待或失败不是自动重提的理由。

## 修改界面

- `~` 对应 `app/`。沿用严格 TypeScript、组件的现有 Props 约定和 `~/components/ui/` 的 shadcn/ui 组件（`components.json` 中的 `new-york`）、`lucide-react` 图标、`app/app.css` 主题变量。弹层、焦点、展开等临时状态就近维护。Zustand 共用 `app/stores/app-store.ts` 的 slices，使用选择器局部订阅，别让流式更新反复重建整个列表。
- 文案同步 `app/locales/zh-CN/`、`en-US/`；命名空间看 `app/i18n.ts`（`common`、`input`、`markdown`、`message`、`page`）。新命名空间也要注册。
- 增改消息部件时检查 `app/types/parts.ts`、`helpers.ts`、`app/components/message/message-part.tsx` 的分组与分发、`parts/` 展示和 `app/lib/export-markdown.ts`。分组后保留原部件坐标。通知不是用户发言，展示工具不代表可批准或重新执行。
- Markdown、公式和代码高亮看 `app/components/markdown/`，验证代码内文本未被当成正文替换。文件显示用 `app/lib/files.ts` 的 `resolveFileUrl`，不要把本地路径直接当可访问地址。复用 `app/services/api.ts` 的认证、错误与 SSE 处理，不向外部 URL 附加本机认证信息。

## 验证

从仓库根目录用 `./tools/fast-check.sh web`；交付代码按[检查与交付](../tools/FAST_CHECK.md)执行 `pre-push --with-web`。流式、重连和草稿样本在 `tests/conversation-stream.test.ts`；涉及服务端时按需看 `ConversationStreamTest`、`WebSettingsTest`、`WebJwtTest`。类型检查不能证明服务端真的只发白名单字段，也不能证明交互已经好用。
