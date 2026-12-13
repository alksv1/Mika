# 使用手机文件夹

打开「文件夹」页（在「设置 › 手机操作 › 文件夹」），可以统一管理两类手机文件入口：

1. **授权文件夹（SAF）**：点「添加文件夹」，通过 Android 系统文件夹选择器授权（支持内部共享存储、外置 SD 卡、网盘及其他文档提供方）。授权后立即可用，名称取所选文件夹名，列表显示简介（如有）、只读/可写状态与异常状态。点目录可查看位置或提供方、编辑或清空简介、重新授权或移除。
2. **下载目录顶层开关（Shell）**：默认关闭的「读取下载目录里的文件」开关，仅补齐系统选择器无法直接授权 `Download` 根目录的缺口。只读 `Download` 顶层普通文件，不含任何子文件夹（`Download/QQ`、`Download/WeChat` 等子目录按需单独走「添加文件夹」授权，互不重叠），且浏览与搜索不泄露未授权子目录名称。内置助手断开时开关保持开启并提示暂不可用，重连后自动恢复，且不影响任何 SAF 目录。

不再提供手动填写任意 `/sdcard/...` 或 `/storage/emulated/0/...` 路径的入口，也不再为 SAF 目录生成影子 Shell 授权。

## 统一标识与单字段简介

- 所有手机目录统一使用稳定的 `/folders/...` 标识（SAF 目录为 `/folders/<hash>`，Download 顶层为 `/folders/download`）。绝不按文件夹名称合并或判断两个目录相同；同名目录通过显示位置或文档提供方清晰区分。
- 每个目录保留单个 `description` 简介字段，按 `/folders/...` 标识保存，覆盖内部存储 SAF、外置 SD 卡、网盘与 Download。用户（设置页）和 Mika（`update_device_directory_description`）均可查看、编辑和清空同一字段。简介仅作定位线索，不代表权限。

## 手机文件工具（统一 4 个）

- `list_device_files`：省略 `path`（或传 `/folders`）时返回全部可用目录的 `/folders/...` 标识、显示位置或提供方、简介、可读/可写/是否递归/是否远程等元数据以及当前不可用目录；传入目录标识时支持有界分页（`cursor`、`limit`、`nextCursor`、`truncated`），包括超过 200 项的大 SAF 目录。
- `search_device_files`：支持指定单个目录（`path`）、多个目录（`paths`），或省略以搜索全部允许的本地目录。跨目录共享时间、访问条目和结果数量预算，自动去重，明确返回已搜索范围、跳过/失败目录与截断原因；网盘等远程提供方目录默认仅在显式指定时搜索。
- `copy_device_file`：将普通文件（SAF 或 Download 顶层）流式导入当前工作区的 `/workspace/inbox/`，单文件上限跟随附件设置，复用空间校验与失败清理。
- `update_device_directory_description`：按稳定 `/folders/...` 标识设置或清空目录简介。

复用通用文件工具 `read_file`、`write_file`、`edit_file`、`share_file(folderPath)` 读写可写 SAF 目录中的 UTF-8 文本（上限 1 MiB，写入/导出须携带最新 `sha256`）。`/folders/download` 为顶层只读目录，通用读写工具会明确提示先用 `copy_device_file` 导入工作区。

## 权限边界与无沙箱设备

- 仅机主自己的任务（手机界面、私聊渠道、定时任务）可访问手机文件；群聊、电脑（MCP）和子任务不注入手机文件工具并拒绝 `/folders/...` 访问。
- 在 Linux 沙箱为 `Unsupported` 的设备上，不向任务注入不可用的 SAF 授权与工具；若开启了下载目录开关且内置助手可用，Download 顶层仍可正常浏览、搜索与导入。
