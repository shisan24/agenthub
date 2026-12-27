# Hermes Hub 安装（另一台 Windows 电脑）
# 用法：把整个文件夹拷过去，右键 install.ps1 →“使用 PowerShell 运行”；
#      或在 PowerShell 里：powershell -ExecutionPolicy Bypass -File .\install.ps1
param([string]$Dest = "D:\hermes-hub")
$ErrorActionPreference = "Stop"

$hermesHome = Join-Path $env:LOCALAPPDATA "hermes"
$py = Join-Path $hermesHome "hermes-agent\venv\Scripts\python.exe"
$hermes = Join-Path $hermesHome "hermes-agent\.hermes\bin\hermes.exe"

if (!(Test-Path $py)) {
  Write-Host "× 找不到 Hermes 的 Python：$py"
  Write-Host "  请先在这台电脑装好并跑过一次 Hermes（桌面 App 或 hermes 命令）。"
  exit 1
}

Write-Host "1/5 复制 Hub 到 $Dest ..."
New-Item -ItemType Directory -Force -Path $Dest | Out-Null
if (Test-Path (Join-Path $Dest "hermes_hub")) { Remove-Item (Join-Path $Dest "hermes_hub") -Recurse -Force }
Copy-Item (Join-Path $PSScriptRoot "hermes_hub") -Destination $Dest -Recurse -Force

Write-Host "2/5 写启动脚本 ..."
$cmd = @"
@echo off
setlocal
set "PYTHONPATH="
set "PYTHONHOME="
if not exist "%LOCALAPPDATA%\hermes\hub" mkdir "%LOCALAPPDATA%\hermes\hub"
cd /d $Dest
"$py" -m hermes_hub serve --host 0.0.0.0 --port 9119 --upstream http://127.0.0.1:9120 >> "%LOCALAPPDATA%\hermes\hub\hub.log" 2>&1
"@
Set-Content -Path (Join-Path $Dest "start-hub.cmd") -Value $cmd -Encoding ASCII

$vbs = 'Set sh = CreateObject("WScript.Shell")' + "`r`n" + ('sh.Run "cmd /c ""' + $Dest + '\start-hub.cmd""", 0, False') + "`r`n"
Set-Content -Path (Join-Path $Dest "start-hub.vbs") -Value $vbs -Encoding ASCII

Write-Host "3/5 登录时自启（HKCU Run）..."
$runVal = "wscript.exe `"$Dest\start-hub.vbs`""
New-ItemProperty -Path "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run" -Name "HermesHub" -Value $runVal -PropertyType String -Force | Out-Null

Write-Host "4/5 改 Hermes：webapp 0.0.0.0:9120 ..."
if (Test-Path $hermes) {
  & $hermes config set webapp.host 0.0.0.0 | Out-Null
  & $hermes config set webapp.port 9120 | Out-Null
  Write-Host "    已设置（重启网关后生效）"
} else {
  Write-Host "    ! 没找到 hermes.exe（$hermes）"
  Write-Host "    请手动执行： hermes config set webapp.host 0.0.0.0 ; hermes config set webapp.port 9120"
}

Write-Host "5/5 防火墙（9119 放行）..."
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if ($isAdmin) {
  try {
    Get-NetFirewallRule -DisplayName "Hermes-Mobile-9119" -ErrorAction SilentlyContinue | Remove-NetFirewallRule -ErrorAction SilentlyContinue
    New-NetFirewallRule -DisplayName "Hermes-Mobile-9119" -Direction Inbound -Protocol TCP -LocalPort 9119 -Action Allow -Profile Any | Out-Null
    Write-Host "    已放行 9119"
  } catch { Write-Host "    ! 防火墙规则失败：$($_.Exception.Message)" }
} else {
  Write-Host "    （非管理员）稍后请用管理员 PowerShell 运行："
  Write-Host "    netsh advfirewall firewall add rule name=`"Hermes-Mobile-9119`" dir=in action=allow protocol=TCP localport=9119"
}

Write-Host ""
Write-Host "==== 安装完成，按顺序做三步 ===="
Write-Host "1) 重启 Hermes 网关（会断开正在跑的会话）："
Write-Host "   & `"$hermes`" gateway restart --detach -y"
Write-Host "2) 启动 Hub（或等下次登录自动起）："
Write-Host "   wscript `"$Dest\start-hub.vbs`""
Write-Host "3) 看配对码："
Write-Host "   cd $Dest ; & `"$py`" -m hermes_hub pair"
Write-Host "手机浏览器打开 http://<这台电脑IP>:9119 （端口 9119）即可。"
