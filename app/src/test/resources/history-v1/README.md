# H01：只读的 v1 迁移对照

固定于 `cf990ebdaf3f2d553574dbd23a67fc2927fd591e`，全合成、无渠道凭据或真实用户文件。
`source.sqlite.gz` 解压为停写关闭后的 **Room 41** 源库；`backup.zip` 是同批 `rikka_hub.db` 快照、
设置、草稿、附件与工具归档。两份库的页布局可以不同。仅在临时目录解压副本，附件 URL 是样本值，
不要访问其绝对路径。`manifest.json` 按源库原始行记录选择与全部候选、引用、未决状态和文件摘要。
另在副本执行 `broken-row.sql` 得到 6 个原始节点、仅 5 个可解码节点的负例。少读一行不能算迁移成功。

生成时未改生产代码：用导出的 41.json 建表（含 Room 身份），在 JVM 用 SQLite JDBC 承接 DAO 和事务，
走 `ConversationRepository.commitConversation → planNodeWrites/applyTo`，逐行经 `readConversationNodes`
核对。附件和元数据使用 `ToolOutputStore`、`ChatDraftManager`、`NodeFavoriteAdapter`，补齐目录与用量行。
备份调用 `DatabaseBackup.createSnapshot`（开启 WAL），用当版 `BackupManager` 的 ZIP 写入段与设置编码，
将 Android 目录和设置来源替换为临时目录与合成设置。不含宿主 FTS 派生索引，不是设备备份/恢复演练。
这是一次性冻结的输入，不用新模型重新生成。H05 另验导入与切换。
