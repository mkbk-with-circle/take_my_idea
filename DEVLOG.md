# 开发日志（DEVLOG）

记录「随手待办」从端侧离线转写原型演进为无网页纯 API + 简约 ins 风个人原生应用的完整迭代历程与关键技术决策。

---

## 2026-12-06 · v1.7 — 去技术化体验与简约 ins 风视觉重构

### 背景与需求
- 面向个人日常使用，App 内不应暴露「服务器 / 远程 / 数据库 / HTTPS / 连接设置」等开发视角概念，只保留真正需要使用的记录与待办功能。
- 将界面整体升级为更轻盈克制的**简约 ins 风**。

### 变更内容
- **彻底剥离技术交互与文案**（`android/src/MainActivity.java`、`android/src/Api.java`）：
  - 移除顶栏「服务器 / 连接设置」按钮及配置弹窗，右上角替换为当日中文日期（如 `12月6日 · 周日`）。
  - 统一改写全部状态提示、空态提示与错误文案为自然语言（如「更新中…」「待整理」「网络暂不可用，当前显示离线内容」）。
- **简约 ins 风视觉系统**（`MainActivity.java`、`android/res/values/styles.xml`、`android/res/drawable/app_icon.xml`）：
  - 建立暖奶白（`#FAF8F5`）画布、纯白细边卡片（`#FFFFFF` / `#EBE6DF`）、燕麦石色（`#F2EFEA`）胶囊与暖炭黑（`#1C1B1A`）主操作色的低饱和高留白配色体系。
  - 「问题」与「想法」标签分别采用莫兰迪陶土奶咖（`#F5ECE7` / `#8F5A42`）与鼠尾草浅绿（`#EEF2EC` / `#566B54`）；录音激活态切换为柔和砖红光晕（`#C85A4B` / `#F8E7E4`）。
  - 同步更新应用桌面图标与系统主题强调色，使弹窗、光标与整体视觉统一。
- **真机验收**：
  - 编译并校验通过签名包 `other/thought-todo-v1.7.apk`（`versionCode=8`），通过 `adb install -r` 覆盖安装至小米 14（`houji`），`loadingProgress=100%`，启动日志零报错。

---

## 2026-12-06 · v1.6 — 架构转型：无网页纯 API、版本化增量同步、免密直连与线上部署

### 背景与架构转向
- 原 v1.5 方案由服务端提供网页待办清单、App 点击「打开待办清单」跳外部浏览器查看，需要输入个人密码登录。
- 新需求明确了更干净的分工：**不提供可直接访问的网页**；云端专注数据组织、管理与大模型归类，本地 App 负责拉取最新数据、本机排版展示以及直接修改；个人独享无需密码登录。

### 关键技术设计与实现

1. **后端纯 API 化与增量同步协议**（`server/store.py`、`server/main.py`）
   - 删除 `server/web/`，服务端不再响应任何静态网页或 Cookie 登录（`/` 与未知路径统一返回 `404`），并拒绝所有携带浏览器 `Origin` 头的请求。
   - 在 SQLite 中引入 `meta(sync_version)` 单调递增版本号，为 `items` 表自动迁移增加 `updated_at`、`revision`、`deleted`（软删除墓碑）字段与索引。
   - 新增 `GET /api/sync?since=<revision>`：
     - `since=0` 返回全量有效条目与未完成队列 `pending_captures`；
     - `since>0` 仅返回 `revision > since` 的变更与软删除墓碑，同时在归并 `item_mentions` 时自动递增原条目的 `revision` 与 `source_count`。
   - 新增手动新建（`POST /api/items`）、软删除（`POST /api/items/{id}/delete` / `DELETE`）及 Android 兼容更新路由（`POST /api/items/{id}/update` / `PATCH`），规避 Android `HttpURLConnection` 不支持 `PATCH` 的兼容性坑。
   - 发现并修复旧库迁移问题：将 `items_revision` / `items_deleted` 索引创建后移至 `ALTER TABLE` 补列之后，确保历史数据库零报错平滑升级。
   - `server/test_flow.py` 扩充至 **12 项自动化测试**并全部通过。

2. **免密直连安全方案**
   - 为避免公网 `todo.mkbk-pku.cn` 进入 Let's Encrypt 证书透明（CT）日志后被扫描器读取待办或盗刷硅基流动额度，服务端支持 `TODO_API_KEY` 静态设备密钥模式（`TODO_PASSWORD_HASH` 变为可选），并将随机生成的 43 位专属密钥写入未入库的 `android/src/AppConfig.java` 直接编译进私人签名 APK。
   - 达成「用户打开即用零密码摩擦 + 公网未授权请求全部 `401`/`404` 拦截」的双重目标。

3. **安卓原生待办清单与本地 SQLite 缓存**（`android/src/LocalTodoStore.java`、`android/src/MainActivity.java`、`android/src/Api.java`）
   - 新增 `LocalTodoStore.java` 封装本地 SQLite 持久化与事务化增量合并逻辑。
   - **版本前进保护**：单条本地修改/删除写回成功后，仅当服务端返回的 `sync_version == local_version + 1` 时才推进本地版本号，避免跳过期间云端后台整理产生的新条目。
   - `Api.java` 将响应体积上限从 256 KB 提升至 4 MB，避免全量同步大量历史待办时截断。
   - 移除外部浏览器跳转，在 App 内实现「记录」与「待办」双页签，支持本地即时搜索/筛选、待整理队列展示与失败重试、一键勾选完成、详情查看、编辑、手动新建、删除与分页追溯原始录音文字。

4. **生产环境自动化部署与实测（`myserver`）**
   - 直接通过 SSH 连通 `myserver`（`8.141.7.250`，Ubuntu，Python 3.12.3，SQLite 3.45.1，宝塔 Nginx 1.28.0）。
   - 定位域名权威解析为宝塔云 DNS（`ns1.baotadns.com`），通过面板云解析接口自动新增 `A` 记录 `todo.mkbk-pku.cn -> 8.141.7.250` 并确认全球/阿里 DNS 生效。
   - 使用 `certbot --webroot` 自动申请 `todo.mkbk-pku.cn` 的 Let's Encrypt TLS 证书，并配置自动续期重载宝塔 Nginx 的 deploy hook。
   - 从本机 `claude-sf` 钥匙串安全提取硅基流动 API Key，写入服务器仅 `root` 可读的 `/etc/thought-todo.env`，部署并启动 `thought-todo.service`（systemd 沙箱运行）。
   - **线上全链路验收通过**：
     - 公网 `https://todo.mkbk-pku.cn/` 与 `/healthz` 返回 `404`；无密钥访问 `/api/sync` 返回 `401`；带 `Origin` 访问返回 `403`；既有 `https://mkbk-pku.cn/` 保持 `200` 不受影响。
     - 真实提交测试文本，硅基流动 `DeepSeek-V4.1-Flash` 约 2.5 秒完成拆解与北京时间日期补全；验证更新、增量同步、软删除与 `systemctl restart thought-todo` 重启持久留存均正常，随后清空测试库交付干净环境。
   - 通过 `adb` 将签名 APK 覆盖安装至小米 14 验证通过。

---

## 2026-12-06 · v1.5（交接基线）

- 完成安卓端离线语音转写链路：`sherpa-onnx` 2.0.3 + `SenseVoice INT8` + `Silero VAD`，支持前台麦克风服务分段转写、仅内存缓冲音频、4000 字符草稿编辑以及超长转写分页查看与 TXT 导出；在小米 14 真机验证离线转写正常。
- 完成后端基础存储、硅基流动 `DeepSeek-V4.1-Flash` 归类提示词、历史相关待办召回与去重合并（`item_mentions`）、请求 ID 幂等防重与有限次数自动重试；10 项模拟测试全部通过。
- 完成 `deploy/` 下的 systemd、Nginx、Caddy 与环境变量模板准备。
