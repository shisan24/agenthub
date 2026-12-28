# Hermes Hub 安装（另一台 Windows 电脑）
# 用法：把整个文件夹拷过去，右键 install.ps1 →“使用 PowerShell 运行”；
#      或在 PowerShell 里：powershell -ExecutionPolicy Bypass -File .\install.ps1 -PublicUrl https://xxx.ts.net
param(
  [string]$Dest = "D:\hermes-hub",
  [string]$PublicUrl = "",
  [switch]$TunnelOnly,
  [switch]$NoFirewall
)
$ErrorActionPreference = "Stop"

$hermesHome = Join-Path $env:LOCALAPPDATA "hermes"
$py = Join-Path $hermesHome "hermes-agent\venv\Scripts\python.exe"
$hermes = Join-Path $hermesHome "hermes-agent\.hermes\bin\hermes.exe"

if (!(Test-Path $py)) {
  Write-Host "× 找不到 Hermes 的 Python：$py"
  Write-Host "  请先在这台电脑装好并跑过一次 Hermes（桌面 App 或 hermes 命令）。"
  exit 1
}

# ---- 对外地址：手机浏览器里打开的地址（局域网 IP 或 HTTPS 隧道域名）----
if (-not $PublicUrl) {
  $ip = (Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
    Where-Object { $_.IPAddress -notlike "127.*" -and $_.IPAddress -notlike "169.254.*" } |
    Select-Object -First 1).IPAddress
  if ($ip) { $PublicUrl = "http://${ip}:9119" }
}
if ($PublicUrl) { $PublicUrl = $PublicUrl.TrimEnd("/") }
if ($PublicUrl -and $PublicUrl -notmatch '^https?://[^/\s]+$') {
  Write-Host "× -PublicUrl 必须是 http://主机[:端口] 或 https://主机[:端口]：$PublicUrl"
  exit 1
}

Write-Host "1/6 复制 Hub 到 $Dest ..."
New-Item -ItemType Directory -Force -Path $Dest | Out-Null
if (Test-Path (Join-Path $Dest "hermes_hub")) { Remove-Item (Join-Path $Dest "hermes_hub") -Recurse -Force }
Copy-Item (Join-Path $PSScriptRoot "hermes_hub") -Destination $Dest -Recurse -Force

Write-Host "2/6 写启动脚本 ..."
$listenHost = if ($TunnelOnly) { "127.0.0.1" } else { "0.0.0.0" }
$cmd = @"
@echo off
setlocal
set "PYTHONPATH="
set "PYTHONHOME="
if not exist "%LOCALAPPDATA%\hermes\hub" mkdir "%LOCALAPPDATA%\hermes\hub"
cd /d $Dest
"$py" -m hermes_hub serve --host $listenHost --port 9119 --upstream http://127.0.0.1:9120 >> "%LOCALAPPDATA%\hermes\hub\hub.log" 2>&1
"@
Set-Content -Path (Join-Path $Dest "start-hub.cmd") -Value $cmd -Encoding ASCII

$vbs = 'Set sh = CreateObject("WScript.Shell")' + "`r`n" + ('sh.Run "cmd /c ""' + $Dest + '\start-hub.cmd""", 0, False') + "`r`n"
Set-Content -Path (Join-Path $Dest "start-hub.vbs") -Value $vbs -Encoding ASCII

Write-Host "3/6 登录时自启（HKCU Run）..."
$runVal = "wscript.exe `"$Dest\start-hub.vbs`""
New-ItemProperty -Path "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run" -Name "HermesHub" -Value $runVal -PropertyType String -Force | Out-Null

Write-Host "4/6 Hermes：webapp 保持本机回环 127.0.0.1:9120，用 webapp.public_url 开登录门禁 ..."
$oldHost = ""; $oldPort = ""; $oldPublicUrl = ""
if (Test-Path $hermes) {
  $oldHost = (& $hermes config get webapp.host 2>$null | Select-Object -First 1)
  $oldPort = (& $hermes config get webapp.port 2>$null | Select-Object -First 1)
  $oldPublicUrl = (& $hermes config get webapp.public_url 2>$null | Select-Object -First 1)
  if ($LASTEXITCODE -ne 0 -and -not $oldPublicUrl) {
    # 少数版本未设置时命令报错；先试探性写一次确认当前网关是否支持 webapp.public_url
  }
  @{ host = "$oldHost"; port = "$oldPort"; public_url = "$oldPublicUrl" } |
    ConvertTo-Json | Set-Content -Path (Join-Path $Dest "webapp-config-backup.json") -Encoding UTF8
  $restore = @"
@echo off
rem 回滚 install.ps1 改动的 webapp 配置（改完重启 Hermes 网关）
if "$oldHost" NEQ "" "$hermes" config set webapp.host $oldHost
if "$oldPort" NEQ "" "$hermes" config set webapp.port $oldPort
"$hermes" config set webapp.public_url "$oldPublicUrl"
"@
  Set-Content -Path (Join-Path $Dest "restore-webapp-config.cmd") -Value $restore -Encoding ASCII

  if (-not $PublicUrl) {
    Write-Host "× 没拿到 -PublicUrl，也没有探测到局域网 IP。"
    Write-Host "  请指定手机访问用的地址后重跑，例如："
    Write-Host "  powershell -ExecutionPolicy Bypass -File .\install.ps1 -PublicUrl https://你的域名.ts.net"
    Write-Host "  本次未改动 Hermes 配置。"
    exit 2
  }

  # 旧版本 Hermes 可能没有 webapp.public_url：先写一次确认支持，不支持就停手，绝不把 9120 自动扩大到 0.0.0.0
  & $hermes config set webapp.public_url $PublicUrl | Out-Null
  $chk = (& $hermes config get webapp.public_url 2>$null | Select-Object -First 1)
  if ("$chk".Trim() -ne $PublicUrl) {
    Write-Host "× 这台电脑的 Hermes 不认 webapp.public_url（当前值：'$chk'）。"
    Write-Host "  请先升级 Hermes 后重试；脚本不会把 9120 改成 0.0.0.0 全网卡监听。"
    Write-Host "  已写入的回滚脚本：$Dest\restore-webapp-config.cmd"
    exit 3
  }
  & $hermes config set webapp.host 127.0.0.1 | Out-Null
  & $hermes config set webapp.port 9120 | Out-Null
  Write-Host "    已设置：webapp.host=127.0.0.1，webapp.port=9120，webapp.public_url=$PublicUrl"
  if ("$oldHost".Trim() -eq "0.0.0.0") {
    Write-Host "    （原配置 webapp.host=0.0.0.0，已收紧为仅本机回环；旧值存在 webapp-config-backup.json）"
  }
} else {
  Write-Host "    ! 没找到 hermes.exe（$hermes）"
  Write-Host "    请手动执行： hermes config set webapp.host 127.0.0.1"
  Write-Host "                 hermes config set webapp.port 9120"
  Write-Host "                 hermes config set webapp.public_url $PublicUrl"
}

Write-Host "5/6 防火墙（9119）..."
if ($TunnelOnly) {
  Write-Host "    纯隧道模式（-TunnelOnly）：Hub 只监听 127.0.0.1，不放行防火墙。"
} elseif ($NoFirewall) {
  Write-Host "    已跳过防火墙设置（-NoFirewall）。"
} else {
  $isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
  if ($isAdmin) {
    try {
      Get-NetFirewallRule -DisplayName "Hermes-Mobile-9119" -ErrorAction SilentlyContinue | Remove-NetFirewallRule -ErrorAction SilentlyContinue
      # 只放行本网段，不给任何网络/任何来源开口
      New-NetFirewallRule -DisplayName "Hermes-Mobile-9119" -Direction Inbound -Protocol TCP -LocalPort 9119 -RemoteAddress LocalSubnet -Action Allow -Profile Any | Out-Null
      Write-Host "    已放行 9119（仅本地子网 LocalSubnet）"
    } catch { Write-Host "    ! 防火墙规则失败：$($_.Exception.Message)" }
  } else {
    Write-Host "    （非管理员）请用管理员 PowerShell 运行："
    Write-Host "    netsh advfirewall firewall add rule name=`"Hermes-Mobile-9119`" dir=in action=allow protocol=TCP localport=9119 remoteip=localsubnet"
  }
}
Write-Host "    9120 始终只给本机：不要给 9120 加防火墙放行规则。"

Write-Host ""
Write-Host "==== 安装完成，按顺序做三步 ===="
Write-Host "1) 重启 Hermes 网关（会断开正在跑的会话）："
Write-Host "   & `"$hermes`" gateway restart --detach -y"
Write-Host "2) 启动 Hub（或等下次登录自动起）："
Write-Host "   wscript `"$Dest\start-hub.vbs`""
Write-Host "3) 在电脑上看配对码（启动日志里不再打印）："
Write-Host "   cd $Dest ; & `"$py`" -m hermes_hub pair"
if ($PublicUrl) {
  Write-Host "手机打开 $PublicUrl （配对码 + Hermes 账号密码登录）。"
  Write-Host "验收：手机能经 9119 登录；另一台设备打不开 http://<本机IP>:9120。"
  Write-Host "若手机登录报 403/私链：说明网关没认出 webapp.public_url，运行 $Dest\restore-webapp-config.cmd 回滚，并升级 Hermes 后重试。"
}
