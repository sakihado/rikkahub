# 工作区、工具范围与后台命令

按 `dd85671b` 的客户端工具路径核对。这里讲产品运行时如何使用工作环境，不是安装指南，也不表示已经按会话实现任意目录隔离。会话的配置来源见[会话与配置](conversation.md)，工具提交和恢复见[执行机制](execution.md)。

## 先分清环境、位置和权限

- **工作区**选定实际执行环境。**工作目录**是命令从哪里开始，以及本地环境从哪里找项目说明。**文件夹**是会话归类。改变目录、减少提示中出现的文件或隐藏控件，都不能证明其余路径已不可访问。
- 是否展示某项操作，要看环境就绪、后端能力、模型工具能力与会话选择。实际派发还要核对资源绑定和当前授权。环境存在、界面曾经显示可用、模型发起调用、操作获准是不同事实。
- 工作区 Shell 与 Android 宿主 Shell 不是一项授权。会话变更环境或收回权限后，不能沿用旧工具表里的挂载、目录或审批。分叉、切换预设和删除会话也不会回滚已经发生的外部写入。

## 本地与 SSH 的差异

| 路径 | 本机 PRoot | SSH |
| --- | --- | --- |
| 工作区工具 | 可按能力提供文件读取、发现、直接写入/编辑、Shell 和后台命令 | 可读文件和执行远端命令；不提供同一套本地发现、直接写入/编辑或后台命令工具 |
| 环境提醒 | 读取可用的本地指令与挂载信息 | 使用远端环境信息，不从本机带入指令、挂载提示或宿主访问 |
| 本机文件 | 本地落点、手机目录挂载和导出各有条件 | 不假设能把远端路径当作手机上的普通文件 |

`ChatToolFactory` 装配 `:tools` 时，把操作限定到这个工作区和文件视图。`WorkspaceOperations` 不提供任意按 ID 查库、换挂载或申请宿主权限的入口。子任务从已过滤的主表确认能力上限，只拿 `ChildFiles` 的受限发现和文本读；复用分页与发现实现，不传主表执行权、Shell 或图片保存。后台任务由 `BackgroundShellManager` 按会话持有，`ShellReceipt` 在启动等待线程前确定接收口，宿主只接保活与文案，不能从输出文本猜测任务归属。

判定能力看 `WorkspaceType.capabilities`、`WorkspaceRepository.layoutOf` 和 `createWorkspaceTools`。**没有直接写文件工具不等于 SSH 只读**，命令能力要单独判断。不要根据「本地」或「远端」标签推断全部权限。

当前普通本地请求由 `WorkspaceEnvironmentReader` 顺序查找 `/root/.agents/AGENTS.md`、`/workspace/AGENTS.md`、当前目录下的 `AGENTS.md`，相同路径去重，缺失、过大或不可读的单项跳过。不是从当前目录逐级向上扫描，也不代表外部智能体采用相同规则。

## 模型能调用什么

`ConversationOptions` 计算选择和实际暴露，`ChatToolFactory` 按本轮环境构造工具。`LocalTurnScope` 与 `Tool.boundTo` 在使用时复核，`WorkspaceEntity.accessKey` 区分资源和本操作的审批规则，而非展示名称。核对实际写入前的检查，不只看控制面板。

- MCP：会话选择服务不代表已连接、同名工具可唯一寻址或操作已经批准。追到 `serverCurrent` 和 `McpManager.callTool`，单项变更不应顺带授权其他工具。
- 技能：有技能文件不等于本轮启用。`createSkillTools` 从已启用且存在的技能生成目录，按需读取正文。技能文字不能授予额外的工作区、Shell 或设备权限。
- 委派：`bindDelegation` 从经过筛选的父工具和当前环境取得受限能力，不直接交出父工具表。只读文件调查不能因为主任务有 Shell 就获得命令执行权。

## 停止回答与终止命令

`ChatService.stopExecution` 核对执行身份后才暂停收件箱并取消对应会话任务。`BackgroundShellManager` 独立维护后台命令。回答停止或聊天页离开都不是命令已退出的证明；需要停止命令时按具体任务操作，并看退出状态。

| 动作 | 后果 |
| --- | --- |
| 模型读取输出 | 按会话和任务校验，读取上次之后的输出。超限可能跳过中间字节。确认已读完终态输出后撤回尚未送达的结束通知。 |
| 用户看日志 | 读取日志尾部，不移动模型的读取位置，也不消费通知。 |
| 命令自然结束或用户在面板终止 | 由退出处理向所属会话投递相应通知。通知不是用户指令。 |
| 模型主动终止 | 工具本身返回结果，不再额外投递同一结束通知。 |
| 撤销工作区或 Shell 能力 | `ChatService.revokeCapabilities` 先解除原会话的任务句柄，再异步请求终止进程。句柄消失不能证明进程已退出。应用重启后不能沿用旧句柄，也不自动补跑命令。 |

定位问题可从 `WorkspaceReminderTransformerTest`、`WorkspaceFileToolsTest`、`WorkspaceStorageMountTest`、`BackgroundShellLogTailTest` 和 `SubagentSourceTest` 选读；后端行为另看 `WorkspaceLayoutTest`、`LocalWorkspaceBackendTest` 与 `SshWorkspaceBackendTest`。设备、远端和真实命令行为不能仅凭单测宣称已验证。
