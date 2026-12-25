# RikkaHub · 日常开发

- 默认在 `sakihado/rikkahub` 的 `main` 工作。先看工作树，不覆盖他人改动、不强推；合并看 `FORK-MERGE-POLICY`，保留本分支行为，不恢复上游更新检查。签名、权限或破坏性变更先确认。
- 按任务读代码，自主选择实现和批次。按职责拆分，行数只是提示。日常无需施工单、验收卡和交接报告。
- 不熟悉的 Kotlin 需求先用 `python3 tools/code-nav.py locate "关键词"`（[功能表](docs/code-navigation.md)），`symbol 名称` 查定义，`impact 名称` 查引用候选和测试。大文件先看 `ast-grep outline`，定点读实现，避免反复整页读取；候选不代替依赖核查与验证。
- 迭代跑 `./tools/fast-check.sh <scope>`，新代码交付前跑一次无过滤 `pre-push`。纯文档只审 diff。按需查[检查与交付](tools/FAST_CHECK.md)或设备的 `../LOCAL_BUILD.md`；跨工作树串行构建，长任务放后台。
- 除非另有要求，验证后提交并推 `origin main`。符合路径规则的 `main` 推送默认构建 Release APK 并按交付说明导出；未完结的中间批次、纯工具/CI 或仅测试改动在末次提交标 `[verify]`（或 `[no-apk]`）只跑验证，需同时打 Debug 包标 `[both]`。简报结果和未验风险，诊断工具按需用。

## 五条架构底线

1. 已加载会话以 `ConversationSession` 为唯一内存权威；只变换最新 `committed`，`preview` 只展示，不反写。
2. 真实副作用先校验执行归属、授权和审批，再过同步持久化屏障；失败不执行，中断重启不自动重放。
3. 局部损坏或外部断连保留原件，局部跳过或失效重建；不另建同步日志、对账表或跨进程补偿状态机。
4. 配置迁移或重写前保留原始字节快照；Room 和序列化向后兼容，历史数据可读。
5. Web 仅暴露获准能力，按白名单投影并脱敏；密钥、凭据不出境。
