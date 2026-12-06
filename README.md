# 随手待办（Thought Todo）

一款面向个人使用的极简离线语音转写 + 智能归类待办应用（当前版本 **v1.7**）。

## 核心架构

项目采用**「云端纯数据整理 + 本机原生排版交互」**分离架构，不提供公开网页入口：

- **安卓客户端（`android/`）**：
  - 简约 ins 风双页签界面（「记录」/「待办」），免登录直连，不向使用者暴露服务器或技术配置概念。
  - **本机离线语音转写**：内置 `sherpa-onnx` + `SenseVoice INT8` + `Silero VAD`，点击一次开始录音、再点一次结束，音频仅在内存中短暂缓冲，转写文字保存在手机本地，不上传任何音频文件。
  - **本地待办管理**：通过版本化增量同步将最新待办缓存到本机 SQLite（`LocalTodoStore.java`），支持离线浏览、即时关键词搜索、按状态（全部 / 未完成 / 已完成）与类型（全部 / 问题 / 想法）筛选、一键勾选完成、详情查看、直接编辑、手动新建、删除与追溯原始录音文字。
- **云端无头 API（`server/`）**：
  - 纯 Python 3 标准库实现（零第三方依赖），仅监听本机回环地址 `127.0.0.1:8767`，由 Nginx 仅对外反代 `/api/`（访问 `/`、`/healthz` 等均返回 `404`）。
  - SQLite（WAL 模式）持久化保存原始记录、待办条目与合并关系，后台线程调用硅基流动 `deepseek-ai/DeepSeek-V4.1-Flash` 对录入文字做结构化拆解与历史语义去重/归并。
  - 采用编译期内置到私人 APK 的专属静态密钥（`TODO_API_KEY`）鉴权，拒绝浏览器 `Origin` 跨域请求，同时兼容可选的密码登录模式。

## 目录结构

```text
thought-todo/
├── README.md                  # 项目说明与构建部署指南
├── DEVLOG.md                  # 完整开发与演进日志
├── server/
│   ├── main.py                # 无头 HTTP API、鉴权、增量同步与在线备份
│   ├── store.py               # SQLite 存储、sync_version 版本控制、召回与归并
│   ├── organizer.py           # 硅基流动 DeepSeek 调用、JSON 校验与指数退避重试
│   └── test_flow.py           # 12 项端到端与边界条件单元测试
├── android/
│   ├── AndroidManifest.xml    # 应用清单（minSdk 26 / targetSdk 34，v1.7）
│   ├── build.sh               # 无 Gradle 极速构建与签名脚本（aapt/javac/d8/apksigner）
│   ├── prepare-offline.sh     # 准备 sherpa-onnx 与 SenseVoice/VAD 离线模型
│   ├── res/                   # 简约 ins 风主题样式与矢量图标
│   └── src/
│       ├── MainActivity.java        # 「记录」与「待办」原生界面与交互
│       ├── LocalTodoStore.java      # 本地 SQLite 缓存与增量合并引擎
│       ├── Api.java                 # HTTPS JSON 客户端
│       ├── AppConfig.java           # （已 gitignore）编译期注入的 API 地址与设备密钥
│       ├── VoiceRecordingService.java # 前台麦克风录音与实时分段转写服务
│       ├── LocalSpeech.java         # sherpa-onnx SenseVoice + VAD 封装
│       └── VoiceFiles.java          # 转写文本分页读取与导出工具
├── deploy/
│   ├── thought-todo.service         # systemd 服务单元（DynamicUser + 严格沙箱）
│   ├── thought-todo-backup.service  # SQLite 在线热备份与 30 天轮转单元
│   ├── thought-todo-backup.timer    # 每日定时备份触发器
│   ├── thought-todo.env.example     # 环境变量模板
│   ├── nginx-todo.conf.example      # 仅反代 /api/ 的独立 HTTPS 虚拟主机模板
│   └── Caddyfile.example            # Caddy 模板
├── scripts/
│   ├── deploy-server.sh             # 一键测试、远端备份、同步部署与健康检查
│   └── ops.sh                       # 线上巡检、日志查看、备份拉取与一键出包
└── other/                     # 已签名 APK 与历史归档
```

## 数据交互协议（App ↔ 云端 API）

除可选的密码登录外，所有 `/api/*` 请求均需携带 `Authorization: Bearer <token>`，且禁止携带浏览器 `Origin` 请求头：

| 端点 | 方法 | 用途 |
| :--- | :--- | :--- |
| `/api/session` | `GET` | 校验当前凭证与连通性 |
| `/api/sync?since=<v>` | `GET` | **版本化增量同步**。`since=0` 返回全量有效待办 + `pending_captures`；`since>0` 仅返回 `revision > since` 的新增/修改/归并及软删除墓碑（`deleted=1`） |
| `/api/captures` | `POST` | 提交草稿文字异步整理（按 `request_id` 幂等去重） |
| `/api/captures/{id}` | `GET` | 查询单条录入的整理状态与新增/补充条数 |
| `/api/captures/{id}/retry` | `POST` | 手动重试整理失败的录入 |
| `/api/items` | `GET` / `POST` | 查询待办列表 / 直接手动新建待办 |
| `/api/items/{id}/update` | `POST`（兼容 `PATCH /api/items/{id}`） | 修改标题、说明、类型或完成状态，返回最新条目与 `sync_version` |
| `/api/items/{id}/delete` | `POST`（兼容 `DELETE /api/items/{id}`） | 软删除条目并递增 `sync_version` |
| `/api/items/{id}/sources` | `GET` | 分页拉取该待办关联的所有原始录入与往期提取摘要 |
| `/healthz` | `GET` | 仅限服务器本机回环调用，检查 SQLite 可读性与整理线程存活 |

> **说明**：为避免 Android 原生 `HttpURLConnection` 对 `PATCH` 方法的兼容性问题，移动端统一通过 `POST /api/items/{id}/update` 与 `POST /api/items/{id}/delete` 写回修改。

## 持久整理与去重机制

- 每次触发整理时，服务端按关键词匹配从 SQLite 召回最多 12 条相关待办，并补入最近活跃的 4 条（携带最多 3 条历史补充摘要）发给模型。
- 模型只能输出结构化 JSON，决定新建条目或引用已有 `existing_id` 归并；写入前校验类型、长度与并发快照（若期间用户编辑过该条，自动回滚重试）。
- 每次归并写入 `item_mentions` 并递增对应待办的 `revision` 与 `source_count`，客户端下次增量同步自动更新「补充 N」标记，并可在详情「原始记录」中追溯所有历史录音文字。

## 本地测试与构建

### 1. 运行后端测试

```bash
cd server
python3 test_flow.py
```

12 项测试覆盖无网页 `404`、拒绝 `Origin`、静态密钥免密模式、全量/增量同步、软删除墓碑、归并去重、并发回滚、自动重试、旧库迁移与在线备份。

### 2. 构建安卓签名 APK

1. 准备好离线模型（已在 `android/.offline-asr/` 时可跳过）：
   ```bash
   android/prepare-offline.sh /path/to/downloads
   ```
2. 创建本地未入库的 `android/src/AppConfig.java`（已加入 `.gitignore`）：
   ```java
   package net.thoughttodo.app;

   final class AppConfig {
       static final String DEFAULT_ORIGIN = "https://todo.example.com";
       static final String DEFAULT_API_KEY = "<43位URL安全随机密钥>";
   }
   ```
3. 使用 JDK 17 与 Android SDK（`android-35` + Build Tools `36.0.0`）构建并安装：
   ```bash
   JAVA_HOME="/Users/<user>/Library/Java/JavaVirtualMachines/jbr-17.0.14/Contents/Home" \
   TODO_KEYSTORE="$PWD/android/.signing/apk.p12" \
   TODO_KEYSTORE_PASSWORD="$(tr -d '\r\n' < android/.signing/password)" \
   android/build.sh "$PWD/other/thought-todo-v1.7.apk"

   adb install -r "$PWD/other/thought-todo-v1.7.apk"
   ```

## 服务器部署与运维

当前生产环境运行于 `myserver`（Ubuntu，Python 3.12.3，SQLite 3.45.1）：

- **程序目录**：`/opt/thought-todo/server/`
- **环境密钥**：`/etc/thought-todo.env`（`0600`，仅 `root` 可读）
- **数据库路径**：`/var/lib/thought-todo/todo.sqlite3`（由 `systemd` `StateDirectory=thought-todo` 管理）
- **服务管理**：
  ```bash
  systemctl status thought-todo
  systemctl restart thought-todo
  curl -s http://127.0.0.1:8767/healthz
  ```
- **HTTPS 反代**：`/www/server/panel/vhost/nginx/todo.mkbk-pku.cn.conf`，Let's Encrypt 证书自动续期并触发 `/etc/letsencrypt/renewal-hooks/deploy/reload-bt-nginx.sh` 重载宝塔 Nginx。
- **在线热备份**（含完整性校验，使用新绝对路径）：
  ```bash
  sudo env TODO_DB=/var/lib/thought-todo/todo.sqlite3 \
    /usr/bin/python3 /opt/thought-todo/server/main.py --backup /root/backups/todo-$(date +%Y%m%d).sqlite3
  ```

## 日常维护与发布脚本

为避免手工修改服务器造成本地与线上漂移，日常迭代统一通过 `scripts/` 下的两个零依赖脚本完成（默认连接 SSH 别名 `myserver`，可在已忽略的 `private/ops.env` 中覆盖 `TODO_SSH_HOST` 等变量）：

```bash
# 1. 部署服务端（自动跑单测 -> 校验 server/ 已提交 -> 远端先热备 -> rsync 同步 -> 重启并校验 /healthz）
scripts/deploy-server.sh
scripts/deploy-server.sh --dry-run          # 仅跑测试并预览同步差异

# 2. 日常巡检、日志与备份
scripts/ops.sh status                       # 查看服务状态、/healthz、条目/失败统计、最近备份、磁盘与证书有效期
scripts/ops.sh logs 80                      # 查看最近 80 行服务日志（-f 实时跟踪）
scripts/ops.sh install-backup               # 一次性安装并启用每日 04:15 自动备份与 30 天轮转
scripts/ops.sh pull-backup                  # 触发远端热备并拉回本地 private/backups/ 校验留存

# 3. 构建并覆盖安装签名 APK（自动读取 AndroidManifest.xml 版本号与本地签名）
scripts/ops.sh apk                          # 构建到 other/thought-todo-v<version>.apk
scripts/ops.sh apk --install                # 构建并直接 adb install -r 安装到已连手机
```

> **维护约定**：
> 1. **先发服务端、后装新 APK**：服务端 API 与 SQLite 自动迁移始终保持对旧版 APK 向后兼容。
> 2. **妥善备份非入库资产**：`android/.signing/`（签名密钥丢失后无法覆盖安装）、`android/src/AppConfig.java`、`/etc/thought-todo.env` 需在密码管理器中留存备份；编译出的 `.apk` 内含 `TODO_API_KEY`，等同密钥，请勿公开分发。
