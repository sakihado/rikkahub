# Android 交互现状核对

供查现状、排错，或在[独立方案与试用](frontend-interaction.md)之后核对可行性。按 `c35905e8` 静态核对，路径会变。**代码能说明动作如何生效，不能证明用户找得到、用得多或喜欢它。** 下表不是菜单设计，也不是已复现的缺陷清单。

用同一任务比较现状和初版方案。先指出用户能观察到的差异，再判断只需改呈现、已有操作可以复用，还是缺少业务能力。例如「输入后停止按钮不再出现」只说明这个入口的条件，不能推断整个系统不能停止，也不能证明加一个按钮就能解决误发。

| 核对场景 | 当前路径与应观察的结果 |
| --- | --- |
| 写好下一句再停止 | `ChatComposerBar.kt` 的 `SendButton` 仅在生成中、输入为空且未编辑时显示停止。普通非空输入点按发送，长按仅添加；历史编辑是另一条路径。沿 `ChatPage.submitInput` → `ChatSendController.decide` 核对实际操作，同时检查草稿、附件和队列。 |
| 临时关搜索与修改模型默认 | 加号面板的搜索选择看 `ChatControlSheet` → `SearchPickerPage`。在 `ModelList` 长按模型进入提供商详情，需再定位该模型，在「内置工具」中设置默认联网方式，见 `ModelSettingsSheet` 的 `searchDefault`。`SettingModelPage` 另管聊天、翻译等用途的默认模型。对照[本次实际提供的搜索能力](../mechanisms/provider.md#为什么换模后联网方式变了)，核实服务与数据去向。 |
| 换模型与换预设 | `ModelPresetCapsule` 显示两者，点击打开模型列表。切预设另从 `ChatControlSheet` 进入 `PresetPickerPage`。核对预览、确认和下一轮实际选择，区分[当前混合绑定](../mechanisms/conversation.md)与 [K06 目标](../core-decoupling-design.md#k06-会话独立化与-runtime-配置契约)。 |
| 中断后继续 | `ChatList` 按 `conversation.replyNode` 和 `continuation.canContinue` 选择可续写回复。重新生成较早节点时，目标可能不是末尾消息。对照错误卡、消息操作与[审批归属](../mechanisms/execution.md#中断以后能相信什么)，区分继续、重答和恢复队列，检查已完成操作是否重复执行。 |
| 停回答与停编译 | `ChatStatusStrip` 可进入后台任务。对照 `ChatPage` 的停止生成和停止指定任务两个动作，核实[后台命令](../mechanisms/workspace.md)的实际状态与退出结果。 |
| 长回答中阅读和复制 | 沿 `ChatList`、`TimelineProjection` 和 `ChatScrollAnchor.kt` 追踪跟随、定位与分支显示。用持续输出、展开工具和键盘弹出检查阅读位置。 |

## 从入口查到结果

- 按问题选读 `ChatSendControllerTest`、`ChatInputStateTest`、`ChatUiInteractionStateTest`、`TimelineProjectionTest`。核对历史候选和恢复看 `service/ConversationPreviewTest` 与 `TurnEngineTest`；[生成链路](chat-generation-pipeline.md)提供跨层入口。离线样本不能代替真机交互试用。
- 选择与实际生效、预览与提交、等待用户与完成执行要分开。页面重建只恢复观察，不重新发送或批准。若缺少业务状态，对照 [K07–K09](../core-decoupling-design.md#k07-收敛会话入口与状态所有权) 的职责边界，不在界面猜测，也不因发现缺口擅自扩展施工范围。
