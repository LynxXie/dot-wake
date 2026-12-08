# Dot Wake（本机版）

这是一份本地 Dot Wake 2.4 源码快照，和 GitHub 上的 GPTWake 唤醒词项目分开维护。Dot Wake 的 Android 端负责接收已配对电脑的指令；Windows 端的中继负责传递指令，执行结果从平板返回。

## 目录

| 路径 | 用途 |
| --- | --- |
| `work/dot-wake-apk/src/main` | Android Manifest、Java 源码和资源 |
| `work/dot-wake-apk/build.ps1` | Windows 本地 APK 构建、签名与验签 |
| `work/dot-control/relay.py` | 局域网 HTTPS 中继；管理端只绑定本机 |
| `work/dot-control/tablet.ps1` | PowerShell 操作入口 |
| `work/dot-control/test_relay.py` | 在本机验证中继，不需要连接真实平板 |

## 运行准备

**实测范围：** 目前仅在一台联想 Y900 平板与 Windows 中继的组合上完成配对并验证基础操作。其他机型尚未实测。

- Windows：PowerShell 7.2+、Python 3 和 OpenSSL；脚本可发现 Git for Windows 自带的 OpenSSL，或在初始化时用 `--openssl` 指定路径。
- 平板：应用声明的最低系统版本为 Android 11（API 30）；这不是对其他设备的兼容性承诺。请安装可信来源的 Dot Wake APK。平板和电脑应在同一个可信局域网；不要把中继端口开放到公网。
- 首次设置时由设备所有者亲自在 Android 设置里启用 Dot Wake 所需的无障碍服务，并按操作需要在 Dot Wake 中打开相应权限。已配对的无线操作不要求持续开启 USB 调试。

## 首次配对（仅新环境）

在仓库根目录运行下面的命令。把占位符换成这台 Windows 电脑自己的局域网 IPv4 地址。已有可用配对时，沿用原状态目录；不要覆盖。

```powershell
Set-Location .\work\dot-control
python -B .\relay.py init --lan-ip '<Windows 的局域网 IPv4>'
.\tablet.ps1 -Action pair -Clipboard
```

在平板上打开 **Dot 控制平板** 设置，将这次生成的配对 JSON 粘贴进去并保存。配对内容能授权设备接入，只通过可信方式传到自己的平板，不要发到聊天、工单或 GitHub；用完可清理剪贴板。在 Windows 同一目录的另一个 PowerShell 窗口运行：

```powershell
python -B .\relay.py serve
```

想停用时，在平板设置页断开此配对，并在 Windows 的中继窗口按 Ctrl+C；不要删除仍需使用的配对目录。

## 日常操作

以下命令在 `work/dot-control` 下运行。先查电量确认连通，再按任务授权选择动作。

```powershell
.\tablet.ps1 -Action battery
.\tablet.ps1 -Action status
.\tablet.ps1 -Action apps
.\tablet.ps1 -Action open -App settings
.\tablet.ps1 -Action navigate -Key home
.\tablet.ps1 -Action screen
```

`battery` 只读电量，`status` 也显示充电状态。打开应用只会尝试启动到前台；若设备弹出需本人确认的提示，由本人在平板上决定。

点击、滑动、长按和输入需要刚获取的 `screen_id`。坐标以该次预览的像素尺寸为准，每次操作后重新观察；前台或焦点变了就重新截图。下面的坐标只用于说明参数，不要照搬到真实界面。

```powershell
# $screenId、$x、$y 等取自刚核对过的预览
.\tablet.ps1 -Action tap -ScreenId $screenId -X $x -Y $y
.\tablet.ps1 -Action swipe -ScreenId $screenId -X $x -Y $y -X2 $x2 -Y2 $y2 -DurationMs 350
.\tablet.ps1 -Action longpress -ScreenId $screenId -X $x -Y $y -DurationMs 600
# 先选中允许编辑的空白框，再取一张新预览
.\tablet.ps1 -Action input -ScreenId $screenId -Text '测试文字'
```

输入只负责填文本。发消息需另行确认目标和内容，并核对应用最终显示的结果。不要把截图、聊天记录或包含个人信息的诊断文件提交到仓库。

## 常见故障

- `tablet_not_polling`：先确认 Windows 中继在运行、平板在同一局域网、配对仍启用。电脑换了局域网 IP 时，使用新状态目录重新初始化和配对。
- `locked`：让设备所有者在平板上正常解锁后再重试，不绕过锁屏。
- 输入未确认或页面切换：先取新截图核对焦点；不要盲目重复点击或发送。

## 从源码构建（可选）

在 Windows 上按 `work/dot-wake-apk/build.ps1` 开头指定的目录准备 JDK 21、Android API 36 平台 `android.jar`、Android Build Tools、R8/D8 和 Python。工具链、签名材料和 APK 不随源码归档。

```powershell
Set-Location .\work\dot-wake-apk
.\build.ps1
```

脚本在本机生成 `build/DotWake.apk`，签名状态保存在本机 `signing/`。新生成的签名不能直接覆盖安装由另一把密钥签过的 APK；不要为测试归档而卸载在用版本。归档不改变已部署的应用或计划任务。

中继测试从 `work/dot-control` 运行 `python -B -m unittest -v test_relay`，使用临时状态和模拟设备。
