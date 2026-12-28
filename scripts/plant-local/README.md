# 用代码启动 Plant 产线（Windows 本机）

把这一句话发给接手的 Codex 即可。

> 请先读 factory-digital-twin-backend/scripts/plant-local/README.md。按“新机器”从源码准备环境，执行一次 verify 确认真实 Plant 产出，再保持 start 运行并告诉我访问地址和登录文件位置。不要打印密码、覆盖现有配置或停止其他项目。缺少软件或授权时请指出具体缺项。

## 新机器

在同一台 Windows 10/11 x64 的已登录桌面会话中操作。先确认有两个仓库的读取权限。已有仓库就检查分支与本地改动，不要覆盖。新目录可以执行以下命令。

```powershell
git clone --branch integrated_Plant --single-branch https://github.com/NoahWorld/factory-digital-twin-backend.git
git clone --branch integrated_Plant --single-branch https://github.com/NoahWorld/factory-digital-twin-platform.git
Set-Location factory-digital-twin-backend
```

后续命令均在后端仓库根目录执行。前端目录名必须是同级的 factory-digital-twin-platform，包含 apps/web/public/samples/Bottling-V2.spp（前端提交 aac0419 或后续兼容版本）。后端已附带 scripts/spp 的可运行源码，不需要第三个仓库、原电脑上的路径、数据库、密钥、IDEA 或旧演示桥接。scripts/spp 以仿真节点 12532fd 为交付基准，后续更新时同时回归脚本和 Java API。

### 1. 检查外部依赖

- 安装且许可可用的 Siemens Plant Simulation 2606，确认在此账号下能正常打开，COM 名为 Tecnomatix.PlantSimulation.RemoteControl.26.6。软件和许可证需自行提供。SPP 可包含脚本，仅在隔离的可信工作站运行可信文件。
- Windows PowerShell 5.1、Node.js 24、pnpm 10.0.0、JDK 21（JAVA_HOME 指向 JDK 根目录）、Maven 3.9、已启动的 Docker Desktop（Linux 容器、Compose v2 或以上）。首次需能下载 npm、Maven、Docker 镜像和可选的 Python 包。
- 三维预览另需 Python 3.12 x64 和 venv。缺 Python 时可先用二维和真实计算。

```powershell
node --version
pnpm.cmd --version
mvn.cmd -version
docker info --format '{{.OSType}}'
docker compose version
[bool][type]::GetTypeFromProgID('Tecnomatix.PlantSimulation.RemoteControl.26.6')
py -3.12 --version
```

### 2. 首次安装与验证

```powershell
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File scripts/plant-local/setup.ps1 -With3D
if ($LASTEXITCODE -ne 0) { throw '安装失败，请先修复上面的错误' }
node scripts/plant-local/local.mjs verify
```

没有 py 启动器时追加 `-Python "实际的Python312目录\python.exe"`。仅二维模式省略 `-With3D`。脚本安装锁文件依赖、按需创建 scripts/spp/.venv、执行 Maven clean verify。升级代码后停止此套应用再重新执行安装。

verify 单独运行，勿和 start 并行。它用真实 Vite 代理登录本地 API，读取并校验内置 SPP，创建一个独立的“水果灌装线 · 验收”项目，等节点解析，按原始参数快速计算 600 秒。预期输出 `PASS: Bottling-V2, 600 seconds, 60 bottles, 3 meters.`。三维安装另检查 `preview: true`。完成后退出应用，保留数据卷和验收项目，不自动保存计算结果。重复执行会再创建一个项目。每个阶段最多轮询约 5 分钟，超时后先查看日志和任务状态。

### 3. 日常启动

```powershell
node scripts/plant-local/local.mjs start
```

保持终端运行。Codex 后台启动时使用隐藏窗口并保留进程与日志位置，确认启动成功再交接。在浏览器打开 [SMT 产线](http://127.0.0.1:25173/#/plant-lines)，使用 admin 登录。初始随机密码仅供本机用户在以下文件中查看，请勿将文件内容粘贴到聊天或提交。管理员修改密码后使用新密码，verify 需要本地登录文件仍然有效。

```powershell
notepad.exe "$env:LOCALAPPDATA\FactoryTwin\plant-local-v1\admin.json"
```

可打开上一步的项目，或点「水果灌装线 → 使用示例 → 创建并解析」。快速计算 600 秒应出货 60 瓶。实时计算可在「运行监控」中验证暂停、继续、倍速、设备状态和 Meter。需要留档时点击「保存结果」。

### 4. 停止与故障定位

等任务结束或在页面停止实时计算，再在应用终端按 Ctrl+C。随后可执行下面的命令停止本套 Docker 服务，保留数据。

```powershell
node scripts/plant-local/local.mjs down
```

- 启动器使用独立 Compose 项目 factory-plant-local-v1。在本机回环地址运行前端 25173、Java 28080、PostgreSQL 25432、Valkey 26379、SeaweedFS 28333。若端口冲突，先确认进程归属，不要批量终止 Java、Node 或 Plant。
- [Java 健康检查](http://127.0.0.1:28080/health) 应返回 HTTP 200。API 自动迁移到至少 V25。首次启动生成的 secrets.json 与 admin.json 在同一目录，和 Docker 数据卷配套，勿删除、提交或发送。仅首次初始化空库，不重置已有管理员。重复启动使用原有数据。
- 解析排队时检查终端中的 SPP 节点是否正在轮询 /api/v1/plant-worker/claim 并返回 200。403 检查 Origin 与共享令牌，503 检查 Java 是否配置节点令牌。一直 processing 时查看 Plant 许可、COM、弹窗与工作站权限。基础检查通过不能证明许可可用，以 verify 为准。
- 无三维时检查 Python 版本和依赖，重新运行带 -With3D 的安装，再用示例创建新项目。若下载文件被 Windows 阻止，请核对受信来源和本机签名策略，不要全局关闭脚本安全检查。
- 本套数据独立于旧的 5173/18080 环境。若要连已有 Java 服务，跳过本套 start/verify，按 [SPP 独立接入](../spp/README.md) 配置单独的节点与被授权的同一密钥。Java 进程读取环境变量后需重启才会生效。不要将令牌放入前端 VITE_ 变量，不要同时启动两份节点消费同一个队列。
