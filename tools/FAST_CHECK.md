# 检查与交付速查

从仓库根目录运行 `./tools/fast-check.sh <scope>`。迭代选最小相关范围，交付检查按代码批次算，不按推送次数算。

| scope | 实际覆盖 |
| --- | --- |
| `app`（默认） | GitHub Debug Kotlin/KSP 编译与 [App 核心组](app-core-tests.txt)，不是全部 App 测试 |
| `ai` | Model、Engine、AI 单测，不编译 App |
| `resources` | App 资源链接与必要的 Manifest 处理，不打包 |
| `web` | React Router 类型生成、TypeScript 和 SSE 测试，不运行 Gradle |
| `pre-push` | Model、Engine、AI、App、资源；桌面默认含 workspace，ARM64 默认不含 |

```bash
./tools/fast-check.sh app --tests '*ConversationSessionTest'
./tools/fast-check.sh :ai:engine:test --tests '*AgentLoopTest'   # ai --tests 只过滤具体协议模块
./tools/fast-check.sh :ui:testDebugUnitTest --tests '*DataTableLayoutTest'
./tools/fast-check.sh pre-push                    # 新代码批次交付前，含分叉合并或冲突解决
./tools/fast-check.sh pre-push --with-web         # 改了 web-ui 则用这条替代上一条
FAST_CHECK_INCLUDE_WORKSPACE=1 ./tools/fast-check.sh pre-push
./tools/fast-check.sh :speech:test                # 涉及时补跑未覆盖的模块
```

`--tests` 会替换默认过滤，不能用来代替交付检查。新增测试确认实际入组；改 wrapper 或[代码导航](../docs/code-navigation.md)跑 `python3 -m unittest discover -s tools/tests -p 'test_*.py'`（和 CI 一致）。`--help` 查参数，`--plan` 和 dry run 不算验证。

- 只调 CI 或只改文档不用 Gradle；文档审 diff 和 `git diff --check`。`src/` 下打包的内容按代码处理。
- 已验证的相同 Git tree、检查范围和构建输入可复用结果。纯分支晋升仅在原目标为源的祖先、结果树与源相同且工作树干净时免重跑。无法确认就跑检查，不能把跳过说成通过。
- wrapper 管理本工作树的锁、`--no-daemon` 和日志（`git rev-parse --git-path fast-check-logs`）。跨工作树仍要串行。保留缓存和内存限制，不例行 clean、全仓格式化或本地 Release/AAB/R8；只格式化改动文件。环境相关的进程/设备测试留给对应环境，不撤 CI 检查。

## CI 和装机

[工作流](../.github/workflows/build-fileapi-debug.yml)只对符合路径规则的 `main` 推送触发。末次提交默认走 `release`（测试通过后构建 ARM64 Release APK，显式标 `[apk]` 同效）；中间过渡批次、纯工具/CI 或仅测试改动标 `[verify]`（或 `[no-apk]`）只跑测试不打包；标 `[both]` 同时构建 Release 和 Debug。纯文档路径不触发。

```bash
gh run list -R sakihado/rikkahub -b main -w build-fileapi-debug.yml -c "$(git rev-parse HEAD)" --json databaseId,headSha,event,displayTitle,status,url
# 仅在确定需要、分支仍指向目标且没有对应运行时手动触发，避免空提交或重复请求
gh workflow run build-fileapi-debug.yml -R sakihado/rikkahub --ref main -f mode=release
```

核对目标提交与模式。打包任务（`release` / `both`）在后台运行 `python3 /workspace/watch_ci_download.py <run_id>`，成功后用 `workspace_export_file` 导出 `RELEASE_APK` 到 `Download/RikkaHub`。`verify` 和可选的 `compose`（模拟器时间线测试）都不交付 APK，无需挂下载监听。失败直接说明原因。

装机里程碑让用户顺手用一两分钟，核心路径正常、体验满意即可。不要求固定 trace、截图或签字。仅出现异常时按需用 `debug_render`、`debug_trace` 等定位。体感不能替代迁移、权限等正确性测试；没测的设备或在线行为不要宣称验证过。
