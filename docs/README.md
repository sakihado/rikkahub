# RikkaHub 文档导航

日常约定见 [AGENTS.md](../AGENTS.md)。从下表选一条路径，链接指向章节时先读该节，缺依据再扩展。委派调查时给出要核实的问题及已知章节或符号，给结果和证据留出篇幅。

## 按任务进入

| 当前要回答什么 | 先读什么 | 何时再往下查 |
| --- | --- | --- |
| 用户想解决什么，体验可以怎样设计 | [产品定义](product.md)、用户给出的经历和约束 | 先明确场景与期望结果。只探索需求就停在需求；初版要能说清操作路径、取舍理由和可观察的结果。 |
| 怎样做一版可以试的交互 | [试用任务与观察方法](references/frontend-interaction.md) | 可以写独立原型。只做原型时不查现有页面、组件、机制或旧施工方案。 |
| 这版方案能否落地 | [架构](architecture.md)、相关[机制](#现行机制与诊断)；交互另看[现状核对](references/frontend-baseline.md) | 带着要验证的问题查真实路径，说明可复用之处、差距与代价，不因实现困难自行降低目标。 |
| 现在有没有、为什么失败、怎样改代码 | [现行机制](#现行机制与诊断)、[工程入口](#开发参考) | 直接查版本、调用方与测试；行为已定的施工按[路线和停点](#施工与待办)接续。 |
| 想留到以后做，或接手一项待办 | [项目待办](todo.md)中对应场景 | 只记事时查重后停。接手设计先看需求和已定取舍，代码线索留到核对时用。 |
| 做完了吗，是否可以撤下计划 | 原始使用场景、已确认取舍、计划验收目标 | 对照真实结果和证据，再看施工说明。区分计划完成、用户问题解决与未验部分。 |

只有当前判断依赖某个事实，或继续操作会带来实际风险时，才在授权内提前核实必要前提。仅提到权限或费用不算。混合请求按交付项分别判断停点；若无指定顺序或必要依赖，先独立设计，再答另行提出的现状问题。已看到实现时，分清既有做法和独立判断。

## 产品与架构

- [产品定义](product.md)：长期方向与取舍依据，不是已发布功能清单。判断现在要投入多少，见[当前阶段与工程尺度](product.md#当前阶段与工程尺度)。
- [整体架构](architecture.md)：[六条架构底线](architecture.md#六条架构底线)解释要防什么；[风险与确认边界](architecture.md#当前阶段的风险与确认边界)区分可自主降级的异常与须先确认的损失。模块职责不代替施工计划。

## 现行机制与诊断

| 想弄清什么 | 从哪里读 |
| --- | --- |
| 草稿、分支、预设和空间如何影响已有会话 | [草稿](mechanisms/conversation.md#从草稿开始保存会话选择) · [分支](mechanisms/conversation.md#改候选与另开会话不同) · [切换预设](mechanisms/conversation.md#切换重用与删除预设) · [空间](mechanisms/conversation.md#现有空间何时起作用) |
| 同名模型走哪条连接，客户端模拟和联网方式如何生效 | [模型、渠道与跨模型接手](mechanisms/provider.md) · [兼容模式](mechanisms/provider.md#客户端兼容模式改变什么) |
| 排队和生成如何推进，停止后能否继续 | [开轮与排队](mechanisms/execution.md#从输入到一轮执行) · [中断与恢复](mechanisms/execution.md#中断以后能相信什么) |
| 历史回复重开后该点哪张审批卡，Web 怎样定位 | [审批与派发](mechanisms/execution.md#工具从提出到完成) · [回复归属与回归](references/chat-generation-pipeline.md#换模后继续同一条回复) · [Web 操作提示](../web-ui/CLAUDE.md#两条事件流) |
| 旧配置迁移、备份恢复或 Web 设置字段变更 | [数据兼容与白名单](architecture.md#7-提交恢复与数据兼容) · [Web 设置投影](../web-ui/CLAUDE.md#先找数据的决定者)；代码导航搜「配置迁移」「备份恢复」「Web 设置脱敏」 |
| 换渠道能否接着原回复做，旧审批、签名和附件会怎样 | [中断后由谁继续](mechanisms/provider.md#中断后由谁继续) · [历史回放](mechanisms/provider.md#新目标能看到哪些历史) |
| 一份材料为什么没有发给模型，能否回读，如何保留 | [可见性、工作笔记与保护](mechanisms/context.md#先区分三件事) |
| 哪些操作会调用模型，为什么没有自动压缩 | [主动交接](mechanisms/context.md#主-agent-主动交接) · [手动维护](mechanisms/context.md#手动维护) · [规划规则](mechanisms/context.md#规划规则) |
| 怎样核对旧证据，估算能否沿用上一步用量 | [历史回读](mechanisms/context.md#回读原始证据) · [请求预算与用量](mechanisms/context.md#请求预算与用量) |
| 工作目录是否等于访问范围，停止生成会不会停止命令 | [环境、位置和权限](mechanisms/workspace.md#先分清环境位置和权限) · [终止后台命令](mechanisms/workspace.md#停止回答与终止命令) |
| 如何在授权范围内检查另一会话的状态、请求和执行结果 | [跨对话调试](conversation-debugging.md) · [请求结构与单次导出](conversation-debugging.md#请求结构与导出不是同一权限) |

## 施工与待办

接手时核对当前代码和测试，按指定范围和停点施工。

| 用途 | 文档 |
| --- | --- |
| 整体施工路线 | [产品内核独立化](core-decoupling-design.md)：模块职责、依赖方向、兼容约束和 K 系列批次 |
| P2 首个子里程碑 | [K06A–D 会话独立化](core-decoupling-design.md#k06-会话独立化与-runtime-配置契约)：旧配置兼容、执行解耦、预设应用与文件夹简化 |
| P2 主会话上下文 | [C01–C10 上下文管理](context-management-design.md#施工地图)：K06D 验收后、K07 前。先拆开计量、工作集和决策，再补 [C03.1 混排与历史工具精简](context-management-design.md#c031-历史操作的协议边界与表示转化)，随后改整理与交接策略 |
| P2 界面接入 | [K07–K09](core-decoupling-design.md#k07-收敛会话入口与状态所有权)：现有界面如何使用可替换的业务入口，不含视觉重写 |
| P2 会话协作 | [D01–D05 会话委派](session-collaboration-design.md#施工地图)：K09 验收后、K10 前，已有会话间单层委派、结果交付及自动接续；K14 后复查 |
| 未排期事项 | [项目待办](todo.md)：记录需求、缺陷、工程改进与探索，查等待条件和专项入口 |

## 开发参考

- **定位代码**：[Kotlin 功能导航](code-navigation.md)按功能查符号和测试；[消息生成链路](references/chat-generation-pipeline.md)从发送、选路、工具执行追到提交与恢复。
- **前端改版**：先[按任务设计与试用](references/frontend-interaction.md)，需要查现状时再[对照 Android 实现与回归](references/frontend-baseline.md)。两者都不是已批准的界面方案。
- **接入能力**：[AI 模块](../ai/README.md)讲协议适配、客户端模拟、认证和账号；[媒体生成](../mediagen/README.md)讲独立生成接口及停止、重试的区别。
- **改动特定模块**：[Web 前端](../web-ui/CLAUDE.md) · [终端](../terminal/README.md) · [Material 配色](../material3/material-color-utilities/README.md) · [Android 权限组件](../app/src/main/java/me/rerere/rikkahub/ui/components/ui/permission/README.md)。
- **验证与交付**：[检查、CI 与 APK 交付](../tools/FAST_CHECK.md) · [多语言工具](../tools/i18n/README.md) · [流式轨迹采集](../tools/trace/README.md)。
- **维护协议测试样本**：[请求体基线](../ai/src/test/resources/request-goldens/README.md) · [流式响应回放](../ai/src/test/resources/stream-traces/README.md) · [ACP 样本](../app/src/test/resources/acp-v1/README.md)。

## 如何使用与维护这些文档

- 产品定义和架构记录长期决策，机制说明描述现行行为，施工计划限定本次要改变什么。三者有差异时，先核对代码、测试和已确认的目标；不要把计划当成现状，也不要把已有缺陷当成永久约束。
- 实现变化时同步更新受影响的机制说明和工程参考。若必须改变已确定的产品语义、架构职责或授权边界，先说明差异并取得维护者确认，不能靠改写长期文档降低验收目标。
- 普通修改不必单独写计划。跨会话事项先查[项目待办](todo.md)，复杂事项按需展开为专项。转入计划时，把原始场景、重要取舍和能区分成败的观察点写进对应验收段。只移除能找到验收依据的部分。例如自动过滤不兼容历史，并不承接让用户选择回传方式的需求。
- 收官时从原始场景核对结果，不只核对批次。未满足的验收要求仍属计划缺口，未纳入的需求留在待办。将仍有效的行为写回相应机制；容易被误改的决定，在原约定旁说明它避免的实际损失，不另建决策表。
- 主动接受的异常风险若影响用户工作、正式版前值得复查且原因不易从代码还原，在对应机制或已有专项用「**当前阶段取舍**」注明触发条件、可能损失、恢复办法或限制及从简理由。只记一处，不另建风险台账，不把示例当成已知故障。
- 确认长期知识和未完项都有去处后，再移除原计划及其入口，通过 Git 历史追溯。只有仍具独立参考价值的材料才另行归档，并标明不再作为施工依据。
