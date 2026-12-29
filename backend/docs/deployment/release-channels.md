# 发布通道决策：`latest` = 稳定版（#98）

> 状态：**待维护者确认的提案**。本 PR 合入即视为 #98 所要求的 recorded confirmation；
> 若维护者选择让 `latest` 继续跟随 main，应改为合入反向决策并同步修改 `build.yml`。
> 本文只记录发布通道决策，不改变任何工作流行为。

## 决策（对 #98 三个必答项）

1. **`latest` 是否只跟稳定版？**
   是，维持当前实现：`latest` 只由纯版本 `v*` 标签推动；`main` 推送只产出
   `main`（多架构 manifest）、`main-amd64` / `main-arm64` 与 `sha-<7>`，永远不触碰 `latest`。
   npm 侧同理：`latest` 只来自版本标签，main 快照走 `next`。
   理由：`latest` 是生产部署的默认拉取值，跟随 main 会把每次合入直接变成生产升级；
   需要滚动跟踪的用户有显式的 `main` 通道，语义比“latest 有时稳定有时快照”清楚。

2. **既有 `latest` 使用者迁移到哪个标签？**
   - 想继续跟踪 main 最新构建：改拉 **`main`**（多架构）或按架构 `main-amd64` / `main-arm64`；
   - 需要可复现部署：改拉 **`sha-<7>`** 提交快照；
   - 生产环境：在 `v1.0.0` 标签创建后改为**显式版本**（`1.0.0` / `1.0` / `1`），不要再依赖浮动标签。
   在首个稳定标签创建之前，`latest` 保持不动是**有意行为**：它等待稳定版，而不是悄悄跟踪 main。

3. **是否按 breaking 宣布？**
   是。对固定 `latest` 的部署而言，更新来源发生变化，按 breaking change 处理：
   在 `v1.0.0` 发布说明中以 Breaking 条目写明，并在 README「发布通道」给出迁移表。

## 不变量

- `latest` / `stable` / semver 只来自 `v*` 标签；预发布标签不进 `latest`。
- `main` 推送不产出任何稳定标签；`v*` 标签推送不产出 `main` 系列标签。
- 回滚路径始终存在：任何历史提交都有不可变的 `sha-<7>` 快照。

## 验证

- 文档与 `.github/workflows/build.yml` 的 tag 规则逐条一致（`latest` enable 条件仅 `refs/tags/v`）。
- 本 PR 为纯文档：决策确认不需要代码改动；若决策被推翻，才需要改 `build.yml` 与本文。
