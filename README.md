# FloraHub

FloraHub 是 [RikkaHub](https://github.com/rikkahub/rikkahub) 的个人分支，一个 Android 上的 AI 聊天客户端。上游已经提供了多服务商接入、会话管理、工具调用、MCP、提示词与助手配置等完整功能，本分支在此之上补了几块自己日常要用的东西：能在手机上跑命令的本地工作区、会话级子代理、可暂停可继续的生成、余额显示、日志落盘、安装包直传，以及若干实际踩到的缺陷修复。

- 应用名：FloraHub
- 包名：`io.github.qcxflora.florahub`
- 维护者：QcxFlora
- 上游项目：https://github.com/rikkahub/rikkahub

本分支与上游保持同源，界面与交互以上游为基础，差异集中在下面列出的部分。除这些差异外，其余行为请参照上游文档与代码。

## 本分支差异

### 1. 本地工作区

内置一个 Ubuntu 24.04 的 proot 环境。AI 在对话中可以直接读写工作区文件、执行 shell 命令，不需要额外的服务器或电脑配合。文件改动、命令输出都留在工作区里，可以反复查看和继续加工。

### 2. 会话级子代理

AI 可以派子代理去跑长任务，子代理隶属于发起它的那条会话：

- `spawn_subagent` 启动子代理后立刻返回，子代理在后台执行；跑完后回复以通知形式送到主会话，不会把对话卡住。
- `send_subagent_message` 向已存在的子代理继续下指令，同样是投递即返回。
- `close_subagent` 关闭子代理，释放它占用的上下文。

没有关闭的子代理会在每一轮对话中被提醒，避免任务被忘在半路。

### 3. 可暂停 / 继续的任务

输入框带暂停按钮。生成中途停下后可以继续，续写的内容接在同一条回复上，而不是新开一条消息，历史记录保持连贯。

### 4. 余额显示

支持两种取数方式：

- **接口模式**：按接口返回余额，10 秒轮询一次。
- **网页模式**：解析服务商网页上的余额，1 秒轮询一次。

生成期间不发起查询，避免和请求抢配额、也避免无意义的流量。

### 5. 运行日志落盘

设置里打开开关后选择一个文件夹，日志按天写入 `florahub-YYYY-MM-DD.log`。崩溃时也有兜底写入，异常退出后仍能拿到最后一段日志。

### 6. 安装包直传

加号菜单里可以把本机已安装应用的 APK 写进工作区的 `APK/` 目录，方便直接分析或转发。该目录每次启动时清空，不会堆积旧包。

### 7. DeepSeek thinking 模式修复

thinking 模式下，带 `tool_calls` 的历史消息如果缺少 `reasoning_content`，请求会被服务端拒绝。本分支补齐该字段，工具调用与思考模式可以同时使用。

### 8. 压缩历史期间不派发通知

上下文压缩进行中不再往外派发通知，压缩完成后再把结果交给模型，避免压缩中途的中间态被当成正式回复。

## 下载

每夜构建（nightly）：

https://github.com/QcxFlora/FloraHub/releases/download/nightly/app-github-arm64-v8a-release.apk

- 只提供 `arm64-v8a` 的包，适用于绝大多数现役 Android 手机。
- nightly 是开发版本，可能不稳定，仅供测试。
- 安装前可用下面的指纹核对签名是否为本人构建：

```
SHA-256: 76e508f1eb6dac0b86be4c09ee0cfb3e69367f31d5a41288d86b631a23de42d7
```

签名一旦更换，已安装的用户只能卸载重装，本地数据会全部丢失。指纹以本节为准。

## 构建

### 环境

- JDK 21（与 Android Studio 自带的 JetBrains Runtime 21 保持一致）
- Android SDK
- Node.js 与 pnpm：`web` 模块的 `preBuild` 会执行 `pnpm run build` 构建前端，缺了会在编译阶段直接失败

### 命令

```bash
./gradlew :app:assembleGithubRelease
```

CI 通过 `-PversionNameOverride` 与 `-PversionCodeOverride` 注入版本信息，本地构建不传这两个参数时使用项目内的默认值。

### 签名所需的两个 secrets

发布流水线依赖仓库里的两个 secret，缺任意一个都会在签名步骤报错退出：

| Secret | 内容 | 用途 |
| --- | --- | --- |
| `KEY_BASE64` | 签名密钥库文件的 base64 文本 | 解码后写入 `app/app.key`，作为 `storeFile` |
| `SIGNING_CONFIG` | 签名配置的 json/键值文本 | 写入 `local.properties`，提供口令与别名 |

`SIGNING_CONFIG` 至少要包含以下字段，缺一个流水线都会拒绝继续：

```
storePassword=...
keyAlias=...
keyPassword=...
```

`storeFile` 不需要写在里面，会被过滤掉，密钥库路径统一由 `KEY_BASE64` 解码得到。

密钥库请自行离线备份。丢失后无法再发布可覆盖安装的新版本。

### 产物

构建产出按 ABI 拆分，发布只上传 `*-arm64-v8a-release.apk` 与 `mapping.txt`，其他 ABI 的包不上传，避免用户下错。源码里 `abiFilters` 同时包含 `arm64-v8a` 与 `x86_64`，后者仅用于模拟器调试。

## 版本号规则

- `VERSION` 文件保存三段式基线，当前为 `3.3.5`，只手工改这一处。
- 展示版本为「基线.流水线号」，例如 `3.3.5.128`；安装包文件名与应用内显示的版本与此一致。
- `versionCode` 取「当前时间戳 / 30 秒」，nightly 与正式版共用同一条递增序列，保证两条线装在同一台机器上时仍然单调递增。超过 Android 上限 `2100000000` 时构建直接失败。
- 正式版发布要求 git tag 与 `VERSION` 内容完全一致，不一致不会出包。

## 已知问题

1. **lint 基线未建立。** 仓库里没有 lint baseline，历史告警也没有逐条确认，lint 结果尚未纳入发布门禁。因此 lint 报出的问题不代表本版新增，也不能作为「无问题」的依据。
2. **只有 arm64-v8a 包。** 32 位设备、x86 设备与部分老机型无法安装。x86_64 产物只在本地调试时存在，不随版本分发。
3. **正式版与 nightly 的覆盖安装限制。** 两条线共用同一条 `versionCode` 序列，装过较晚的 nightly 之后再装较早的正式版，会因 `versionCode` 更低被系统拒绝安装，只能卸载后重装，本地数据会丢失。反方向（先正式版、后 nightly）通常可以直接覆盖，前提是 nightly 的构建时间更晚。

## 许可证与致谢

本项目基于 [RikkaHub](https://github.com/rikkahub/rikkahub)，遵循 **GNU Affero General Public License v3.0（AGPL-3.0）** 发布，完整条款见仓库根目录的 `LICENSE`。

- 上游作者与贡献者的版权归其本人所有，本分支不主张对上游代码的所有权。
- 本分支的修改同样以 AGPL-3.0 授权，分发本应用或其衍生版本时必须保留版权声明与许可证文本，并向接收者提供对应源码。
- 上游项目地址：https://github.com/rikkahub/rikkahub

感谢 RikkaHub 的作者与所有贡献者，这个项目的基础几乎全部来自他们。
