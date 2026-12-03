# Android 地图对话服务

单用户 Linux 服务通过 HTTPS 接受 Android 对话请求，并通过标准输入输出连接 Codex App Server 0.172.0-alpha.2。Codex 使用 DeepSeek 官方 Responses 接口。手机执行已注册的地图工具；发送文字时只传文字，模型需要地图资料时才由手机返回工具结果。GPX 附件在本地解析。公网搜索会向 Waymarked Trails 发送搜索词，远程导入读取对应的 OpenStreetMap 徒步路线主线。

## 安装

在 Debian 或 Ubuntu 的 x86_64 / arm64 主机上，从交付包解压后的目录执行以下命令，把示例地址替换成可从手机访问的服务器 IPv4 地址或域名。

```sh
sudo ./install.sh 203.0.113.10
sudo cat /etc/organicmaps-assistant/phone-connection
```

安装器提示输入 DeepSeek 密钥，也可指定仅管理员可读的密钥文件，例如 `sudo MAP_KEY_FILE=/root/deepseek.key ./install.sh 203.0.113.10`。它校验官方 Codex 二进制的 SHA-512，为服务创建独立 Linux 用户、systemd 服务、私有会话目录、HTTPS 证书和手机访问令牌。

默认监听 TCP 8443。如果端口已占用，可以选择空闲端口，例如 `sudo ./install.sh 203.0.113.10 18443`。重跑安装器会沿用已有的密钥、证书和对话，省略端口时沿用上次保存的端口。允许手机通过主机和云防火墙访问所选 TCP 端口，并使用新生成的手机连接地址。

点 Android 地图首页底栏最左侧的「聊天」打开地图助手，点右上角菜单的「连接设置」，分别粘贴上述文件的两行内容。第一行包含 HTTPS 地址和 SHA-256 证书指纹，第二行是此私人服务的访问令牌。通过可信渠道获取配对信息。手机会检查证书指纹、有效期和主机名。也可以使用有公开受信证书的 HTTPS 反向代理地址。在轨迹详情中也可以点「问这条轨迹」。

要制作安装即可对话的个人 APK，把服务器的 `phone-connection` 文件安全地放到构建机的私有目录。在 `android` 目录运行 `./gradlew --no-build-cache :app:assembleGoogleDebug -PmapAssistantProfile=/私有目录/phone-connection`。这个参数仅为 Google Debug 包提供默认连接，手机中手动保存的设置优先。个人 APK 含有访问该服务的凭据，应通过私有渠道交付。公开分发时省略该参数。

## 操作与验证

地图首页打开助手使用地图选点或地图中心，也可以直接在地点详情点「问这个地点」。聊天顶部显示提问时的地点和经纬度，点位置栏即可在地图上查看该点。选择轨迹上的点时还会显示距起点的里程。

地图助手会逐段显示模型回复。点聊天页右上角的「历史」可离线翻看本机保存的对话，按最近更新排序。新版保存对话的地图位置，重开后可以在原位置继续提问。旧记录缺少位置且无法与当前选择对应时，可直接阅读。

对话和历史记录都可显示 Markdown 表格、清单、引用和代码块。宽表格可左右滑动，图片链接可点开查看。回复中的 JSON、GeoJSON 和 GPX 示例可直接阅读，导入轨迹需要选择 GPX 附件或在线搜索结果。

- 在轨迹详情问「这条轨迹周六最高点风大吗？」。天气工具与地图共用 Open-Meteo 缓存；结果含地点时区、获取时间、日出日落、降雨概率和阵风。
- 问「手机收藏里有哪几条西山轨迹？」；问线上路线时可使用「在线搜索 Westweg」。在线候选注明数据来源，并可继续要求导入选中的路线。搜索词、路线及路况的覆盖取决于数据源。
- 选取 GPX 后说「帮我导入这个文件」，或对已保存轨迹说「在第 5 公里标一个水源」。成功后点「在地图上查看」。网络中断可重试同一轮请求；打开「离线工具」可直接使用本地操作。
- 在服务器运行 `systemctl status organicmaps-assistant` 查看状态。会话及重试记录位于 `/var/lib/organicmaps-assistant`，认证配置位于 `/etc/organicmaps-assistant`。配置使用单个私人访问令牌。
- 服务回归测试使用 `python3 -m unittest test_server`（本目录，依赖 aiohttp）。Android 的 `MapChatLiveTest` 在设置 `MAP_TEST_ENDPOINT` 和 `MAP_TEST_TOKEN` 后可验证真实 TLS、模型与天气、在线搜索工具，消耗测试提供商的模型额度。
