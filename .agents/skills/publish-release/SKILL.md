---
name: publish-release
description: Use this skill when users request to publish an release update.
---

# Publish Release

本仓库为独立维护的 `sakihado/rikkahub`。仅在 `main` 核对提交并准备更新日志。
`main` 无上游定时发布或版本标签发布工作流，不要向上游仓库写入，也不要通过打 tag 触发发布。
按 `tools/FAST_CHECK.md` 获取测试通过的未签名 APK；这不等于正式发布。
正式签名、创建 Release 或上传商店需要另行确认方案与授权。

## 更新日志

- 查看从上一次release tag到当前commit的修改
- 总结更新内容并生成更新日志, BUG修复和UI调整尽可能合并，确保总更新日志条目数量不超过 10条
- 日志中避免出现技术名词
- 每条只写一句话，说清核心功能即可；不要附带同一功能的次要行为、交互细节或提示类改动（如「多张图片左右滑动切换」「为空时显示提示并可跳转设置」），这些直接省略
- 功能条目中文不超过 20 个字，英文同样简短；合并的 BUG 修复/UI 调整条目可以例外，但只列问题本身

使用以下格式:

```markdown
更新内容:

- xxx
- xxx

Updates:

- xxx
- xxx
```

(双语更新日志)

更新日志生成完后，请求用户确认更新日志是否合理，等到用户确认后再继续。
