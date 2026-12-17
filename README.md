# nTv 插件

频道插件通过 [Release](https://github.com/buhanzhe/ntv-plugin/releases/latest) 中的 JAR 地址导入。[plugins.json](https://github.com/buhanzhe/ntv-plugin/releases/latest/download/plugins.json) 仅列出 Python 运行时，供 nTv 按系统版本和 CPU 架构下载并校验。

[文件浏览](plugins/file-browser/README.md) · [TVBox](plugins/tvbox/README.md) · [BL](plugins/bl/README.md) · [Python](plugins/python/README.md) · [TVBus](plugins/tvbus/README.md)

支持自动更新的 nTv 可通过本地 TXT 导入以下频道。`latest` 分支指向最近正式发布的版本。旧版客户端如果提示缺少 SHA-256，请使用带校验值的兼容列表。

```text
视频,#genre#
BL 哔哩哔哩,https://raw.githubusercontent.com/buhanzhe/ntv-plugin/latest/plugins/bl/dist/bl.jar
TVBox,https://raw.githubusercontent.com/buhanzhe/ntv-plugin/latest/plugins/tvbox/dist/tvbox.jar?url=http://www.饭太硬.cc/tv
文件浏览,https://raw.githubusercontent.com/buhanzhe/ntv-plugin/latest/plugins/file-browser/dist/file-browser.jar
```

TVBox 的 `url` 参数可替换为自己的配置地址。

发布打包使用 `python scripts/prepare_release.py v1.1.1 --output release`，输出目录须为空。正式发布时将 `latest` 分支快进到与版本标签相同的提交，并核对 Raw 文件与 Release 附件的校验值。
