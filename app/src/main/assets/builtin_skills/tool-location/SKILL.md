---
name: tool-location
description: >-
  Where to install standalone tools and helper binaries. Use whenever you are about to
  download, build or install a CLI tool, SDK, or helper script, or when the user asks where
  tooling should live on disk.
---

# 工具安装位置

工作区里所有自建工具、命令行程序、脚本、临时下载的二进制，统一装在一个固定文件夹里，不要散落在项目目录或用户目录。

默认目录：`/workspace/KouGu`

## 规则

1. **默认装进 `KouGu`**
   解压、编译、`pip install --target`、`npm install --prefix`、下载的二进制，都把落地路径指到 KouGu 下面，按工具名分子目录：
   `KouGu/<tool-name>/`

2. **例外只有一类：项目自己的构建依赖**
   如果某个工具是该项目打包过程必需、且构建脚本会按相对路径查找的（例如 `gradle` wrapper、项目内 `node_modules`、`package-lock` 锁定的依赖），就留在项目里，不要搬去 KouGu。

3. **不要把工具产物写进用户的数据目录**
   传输区（`落雨传输区`）、工作区根目录、`Download` 都不是安装位置，只用来交付成品。

4. **装完把路径告诉用户**
   说明装到了哪里、怎么调用，不要只留下一堆文件。

## 反例

- 把 `ffmpeg` 解压到 `/workspace` 根目录 —— 位置不对，应该 `KouGu/ffmpeg/`
- 把脚本丢进项目 `src/` 下 —— 会被版本控制吞掉，应该 `KouGu/`
- 把工具装进 `/tmp` —— 重启就没了
