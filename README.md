# Zhihu-Reader

## 介绍
<!-- Plugin description -->
在 Android Studio / IntelliJ IDEA 侧边栏内嵌知乎网页，刷关注动态、推荐、热榜、收藏，读正文、看评论、回评论。

登录一次后会话由内置浏览器保存，不需要手动粘贴 cookie。不抓接口、不处理签名，不会因为知乎改版而失效。

工具条：关注 / 推荐 / 热榜 / 收藏 / 消息 / 刷新 / 在系统浏览器打开。
<!-- Plugin description end -->

## 环境要求
- Android Studio 2024.2（AI-242）及以上，或对应版本的 IntelliJ IDEA
- 使用 IDE 自带的 JetBrains Runtime（含 JCEF 内嵌 Chromium）

## 安装
- 插件市场：`Settings` > `Plugins` > `Marketplace` 搜索 `Zhihu-Reader`
- 本地安装：`Settings` > `Plugins` > 齿轮 > `Install Plugin from Disk`，选择 `build/distributions/Zhihu-Reader-1.1.0.zip`

## 构建
```bash
./gradlew buildPlugin
```
产物位于 `build/distributions/`。

## 说明
基于 [NewNoviceChen/Zhihu-Reader](https://github.com/NewNoviceChen/Zhihu-Reader)（Apache-2.0）改造：数据层替换为 JCEF 内嵌页面，不再直连知乎接口。
