#!/usr/bin/env bash
# 构建 AgentHub 鸿蒙端 unsigned HAP（本机验证过的最小命令）。
# 关键：hvigorw.bat 在 DevEco 26 安装目录下找不到内置 JRE（它找 <install>/tool/jre，实际是 <install>/jbr），
#       必须显式设置 JAVA_HOME，否则 PackageHap 阶段报 "spawn java ENOENT"。
set -euo pipefail

DEVECO="${DEVECO_HOME:-C:/Program Files/Huawei/DevEco Studio}"
export JAVA_HOME="$DEVECO/jbr"
export PATH="$DEVECO/jbr/bin:$DEVECO/tools/node:$PATH"

cd "$(dirname "$0")"
"$DEVECO/tools/hvigor/bin/hvigorw.bat" assembleHap --mode module -p product=default -p buildMode=debug --no-daemon "$@"
echo "HAP: $(pwd)/entry/build/default/outputs/default/entry-default-unsigned.hap"
