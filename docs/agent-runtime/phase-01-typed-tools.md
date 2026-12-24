# Agent-01 · 轻量 typedTool

[总纲](../agent-runtime-plan.md) · 节点 A 的第一批。保留 `Tool` / `InputSchema.Obj` 和 Provider 的接口与序列化形状。

- 使用现有 Kotlin Serialization 的扁平参数描述符，按序列化名称、字段类型和默认值推导 properties 与 required；描述显式提供。复杂或动态 Schema 仍手写，不做反射、注解或 KSP 框架。
- 审批与执行使用同一个纯解码规则；错误在门控处拒绝，不能吞掉业务异常、取消或泄露原始参数。保留已有授权与历史隔离。
- 试点 `use_skill`、`conversation_search`，保持工具名、有效参数、提示词、结果结构和访问范围。旧工具并存。
- 验证：类型、字段别名、必填/默认、非法参数、已批准状态复检、新旧混合批次、试点兼容；无过滤 `./tools/fast-check.sh pre-push`。

### 最新交接

- 基线 `ba58cfd6`，分支 `feat/agent-runtime`；代码 `3f814140` 已推送开发分支。
- AI 定向 34 项通过；无过滤 pre-push：AI 348、App 核心 468，零跳过、失败或错误。未调用外部模型。
- 下一步：[Agent-02](phase-02-parallel-tools.md)，不改 UI、数据库与 ACP。
