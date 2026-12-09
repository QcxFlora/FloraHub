---
name: secrets-vault
description: >-
  How to store and use API keys, tokens and passwords. Use whenever a credential is involved:
  reading one for a request, saving a new one, or wiring it into git, curl, or a build script.
---

# 密钥存放

所有 token、API key、密码、私钥，集中放在一个权限受控的目录里，**永远不要**写进会被看见的地方。

默认目录：`/workspace/.secrets/`（权限 `700`，文件权限 `600`）

## 规则

1. **一个密钥一个文件**
   `/workspace/.secrets/github.token`、`/workspace/.secrets/openai.key`
   文件名说明用途，不要把所有密钥塞进一个文件。

2. **绝不写进这些地方**
   - git remote URL：`https://user:TOKEN@github.com/...`
   - 命令行参数：`curl -H "Authorization: Bearer sk-xxx"`
   - 提交进仓库的配置文件、`.env`、脚本
   - 日志、报错信息、聊天记录
   - 代码常量

   这些位置会被 `git remote -v`、`.git/config`、shell 历史、日志采集、截图一起带出去。

3. **使用时从文件读，不落进命令行**
   ```bash
   # 对
   TOKEN=$(cat /workspace/.secrets/github.token); curl -H "Authorization: Bearer $TOKEN" ...
   # 错：token 会进 shell 历史
   curl -H "Authorization: Bearer <token>" ...
   ```

   git 认证用 credential helper 从文件读，不要塞进 remote：
   ```bash
   git config credential.helper '!f() { echo "username=x-access-token"; echo "password=$(cat /workspace/.secrets/github.token)"; }; f'
   ```

4. **输出里不回显**
   报告结果时写「已配置」「认证通过」，不要把密钥值或它的前后几位打印出来。

5. **发现明文泄露，先提示轮换**
   在仓库配置、脚本、日志里看到明文凭据，第一件事是告诉用户去作废并重新签发，再继续手上的活。
   只换新不吊销等于没处理：旧的那把仍然能用。

6. **不把密钥写进工作区快照**
   如果项目要打包或分享，确认 `.secrets` 和任何含密钥的文件都在忽略列表里。
