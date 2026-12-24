# Agent-01～06 · 交付与验收

[执行总纲](../agent-runtime-plan.md) · [任务体验](phase-05-subagent-experience.md) · [执行目标与交接](phase-06-execution-handoff.md)

代码验收提交 `e835db888d764ac0cddf3286cd5a4a475c8860b4`，已同步 `origin/main` 的 `0830659f`。仅推送 `feat/agent-runtime`；此次记录更新仅改文档。相对该主线未另改 Room、Schema 或 ACP。

## 已验证

- 合并后运行 `resources`、`:app:compileGithubDebugAndroidTestKotlin` 和 `FAST_CHECK_INCLUDE_WORKSPACE=1 ./tools/fast-check.sh pre-push --with-web`。AI 354、App 核心 574、Workspace 76、Web 5，共 1,009 项，零失败、零跳过。含增量复用；定向测试不另计。记录 `.git/fast-check-logs/20261224T153512Z-pre-push.dq0Sh6/result.txt`。
- [GitHub Actions 51616605020](https://github.com/sakihado/rikkahub/actions/runs/51616605020)，`mode=compose` 成功，未打包交付 APK。已核对 `timeline-compose-reports` 中 API 35 的 `TimelineComposeTest` XML：源码中的 9 个测试均执行，零失败、错误或跳过。
- 新增 `delegatedApprovalUsesOriginalCallAndShowsScope`、`delegatedStopTargetsOnlyTheRunningNonTailPart`、`delegatedReceiptOpensDetailsAndReadsSourceOnlyOnUserAction`。其余 6 项覆盖表格、滚动、分支定位、待审批编辑、翻译和消息气泡。模拟器使用真实 ChatList 与受控回调；实际父子取消、审批重建、目录撤权和交接分支另由本地测试验证，不是在线端到端调用。

## 待用户确认后验收

1. 真机：先核对已安装数据库版本与构建兼容性，再测升级和 Project 会话迁移。切换项目、分叉、换模型，确认旧分支不能继续使用过期审批。
2. 真机：并发读取及双任务乱序完成时滚动、折叠、返回页面；单停不影响兄弟任务。父 Stop、进程死亡、恢复时检查已提交结果不重跑，未知操作须重新决策。
3. 真机：授权变化、挂载切换、大目录内存与长消息性能。核对文件预览只在点击后读取当前文件；在在线授权前不调用真实付费模型或搜索服务。
4. 在线：经同意后验证实际供应商工具调用、Token/费用、搜索来源、限流与长任务表现。

本轮不自动合回 `main`，不启动 ACP。后续若获准合并，先在开发分支同步最新主线并复核交叉改动和必要回归。
