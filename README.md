# nTv 插件

频道插件通过 [Release](https://github.com/buhanzhe/ntv-plugin/releases/latest) 中的 JAR 地址导入。[plugins.json](https://github.com/buhanzhe/ntv-plugin/releases/latest/download/plugins.json) 仅列出 Python 运行时，供 nTv 按系统版本和 CPU 架构下载并校验。

[文件浏览](plugins/file-browser/README.md) · [TVBox](plugins/tvbox/README.md) · [BL](plugins/bl/README.md) · [Python](plugins/python/README.md) · [TVBus](plugins/tvbus/README.md)

TVBox 使用自己的配置地址，通过 JAR 地址的 `url` 参数传入。

发布打包使用 `python scripts/prepare_release.py v1.1.0 --output release`，输出目录须为空。
