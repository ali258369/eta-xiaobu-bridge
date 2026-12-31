#!/system/bin/sh
# EtaXiaoBuBridge v0.3.3 一键部署脚本（Android Root / sh）
# 用法:
#   sh deploy.sh [APK路径]
#   DRY_RUN=1 sh deploy.sh        # 只打印将执行的动作，不落盘
# 说明: 幂等执行；只 force-stop 小布 com.heytap.speechassist，
#       绝不 kill / force-stop io.github.mangi.eta.coexist（Eta）。
#       不写 LSPosed 配置数据库（LSPosed 启用模块/作用域需人工在管理器 UI 勾选）。
#       不重启设备、不改 All In 网关配置。

set -u

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
APK="${1:-}"
if [ -z "$APK" ]; then
    for c in "$SCRIPT_DIR/小布桥接插件-v0.3.3.apk"; do
        [ -f "$c" ] && APK="$c" && break
    done
    APK="${APK:-$SCRIPT_DIR/小布桥接插件-v0.3.3.apk}"
fi

XIAOBU="com.heytap.speechassist"
ETA="io.github.mangi.eta.coexist"
ALLIN="com.gaeul.allin"
BRIDGE="com.eta.xiaobu.bridge"
A11Y_COMP="$BRIDGE/$BRIDGE.BridgeAccessibilityService"
GATEWAY="http://127.0.0.1:3425"

DRY_RUN="${DRY_RUN:-0}"

say()  { echo "[deploy] $*"; }
warn() { echo "[deploy][WARN] $*"; }
die()  { echo "[deploy][FAIL] $*" >&2; exit 1; }

# ------------------------------------------------------------------ root
if [ "$(id -u 2>/dev/null || echo -1)" != "0" ]; then
    if command -v su >/dev/null 2>&1; then
        say "当前非 root，尝试通过 su 重新执行..."
        exec su -c "sh '$0' '$APK'"
    fi
    die "需要 root 权限（请用 su 后执行）"
fi

say "开始部署 EtaXiaoBuBridge v0.3.3（APK=$APK）"

# ------------------------------------------------------- 1. 基础包检查
say "步骤 1/6: 检查设备包名..."
PKGS=$(pm list packages 2>/dev/null || true)
echo "$PKGS" | grep -q "package:$XIAOBU$" || die "未找到小布 $XIAOBU，请先安装小布（已验证 13.5.2）"
echo "$PKGS" | grep -q "package:$ETA$" || die "未找到 Eta $ETA"
if ! echo "$PKGS" | grep -q "package:$ALLIN$"; then
    warn "未找到 All In 网关 $ALLIN：仅桥接兜底问答需要网关 $GATEWAY，可继续部署"
fi
if ! echo "$PKGS" | grep -q "package:$BRIDGE$"; then
    say "桥接 App $BRIDGE 尚未安装（将由步骤 2 安装）"
fi
for p in "$XIAOBU" "$ETA" "$ALLIN"; do
    v=$(dumpsys package "$p" 2>/dev/null | grep -m1 "versionName=" | tr -d ' ')
    [ -n "$v" ] && say "  $p $v"
done

# ---------------------------------------------------------- 2. 安装 APK
say "步骤 2/6: 安装桥接 APK..."
[ -f "$APK" ] || die "APK 不存在: $APK"
if [ "$DRY_RUN" != "1" ]; then
    OUT=$(pm install -r "$APK" 2>&1) || die "pm install 失败: $OUT"
    echo "$OUT" | grep -qi "Success" || die "pm install 未返回 Success: $OUT"
    say "  安装成功: $OUT"
    VER=$(dumpsys package "$BRIDGE" 2>/dev/null | grep -m1 "versionName=" | tr -d ' ')
    say "  已安装版本: $VER"
    # 无障碍守护需要 WRITE_SECURE_SETTINGS（root 授予；失败仅警告）
    pm grant "$BRIDGE" android.permission.WRITE_SECURE_SETTINGS 2>/dev/null \
        && say "  已授予 WRITE_SECURE_SETTINGS" \
        || warn "  WRITE_SECURE_SETTINGS 授予失败（无障碍守护无法自动写回，需手动保持无障碍开启）"
else
    echo "[dry-run] pm install -r $APK"
    echo "[dry-run] pm grant $BRIDGE android.permission.WRITE_SECURE_SETTINGS"
fi

# ----------------------------------------------- 3. 追加无障碍服务
say "步骤 3/6: 追加桥接无障碍服务（保留原值）..."
if [ "$DRY_RUN" = "1" ]; then
    echo "[dry-run] settings get secure enabled_accessibility_services"
    echo "[dry-run] settings put secure enabled_accessibility_services <原值[:$A11Y_COMP]>"
    echo "[dry-run] settings put secure accessibility_enabled 1"
else
    ORIG=$(settings get secure enabled_accessibility_services 2>/dev/null)
    [ "$ORIG" = "null" ] && ORIG=""
    if [ -z "$ORIG" ]; then
        NEW="$A11Y_COMP"
        say "  原值为空，直接设置桥接服务"
    else
        case ":$ORIG:" in
            *":$A11Y_COMP:"*) NEW="$ORIG"; say "  无障碍原值已包含桥接服务，无需追加" ;;
            *) NEW="$ORIG:$A11Y_COMP"; say "  已在原值后追加桥接服务（原值保留）" ;;
        esac
    fi
    if [ "$NEW" != "$ORIG" ]; then
        settings put secure enabled_accessibility_services "$NEW" || die "写入 enabled_accessibility_services 失败"
    fi
    settings put secure accessibility_enabled 1 || die "写入 accessibility_enabled 失败"
    CUR=$(settings get secure enabled_accessibility_services 2>/dev/null)
    echo "$CUR" | grep -q "$A11Y_COMP" || die "无障碍服务校验失败：$CUR"
    say "  无障碍当前值: $CUR"
    say "  accessibility_enabled=$(settings get secure accessibility_enabled 2>/dev/null)"
fi

# ------------------------------------------------ 4. LSPosed 模块提示
say "步骤 4/6: 检查 LSPosed 模块与作用域（只读提示，不写数据库）..."
if echo "$PKGS" | grep -qE "package:(org\.lsposed\.manager|io\.github\.libxposed)"; then
    say "  已检测到 LSPosed 相关包"
else
    warn "  未检测到 LSPosed 管理器包，请确认设备已安装并启用 LSPosed（API 102）"
fi
say "  【需人工确认】LSPosed 管理器 → 模块 → 启用「Eta 小布桥接插件」($BRIDGE)"
say "  【需人工确认】作用域勾选：$XIAOBU（必需）与 $ETA"
say "  提示：模块 APK 的 META-INF/xposed/scope.list 已声明上述两个作用域；staticScope=true。"

# -------------------------------------------------- 5. 重载小布进程
say "步骤 5/6: 重载小布以加载模块（绝不碰 Eta）..."
if [ "$DRY_RUN" = "1" ]; then
    echo "[dry-run] am force-stop $XIAOBU"
else
    am force-stop "$XIAOBU" || warn "force-stop $XIAOBU 失败（可手动划掉小布）"
    say "  已 force-stop 小布；未触碰 $ETA"
fi

# --------------------------------------------------- 6. 结果与验收
say "步骤 6/6: 完成。验收步骤："
say "  1) 打开桥接 App 可查看/修改设置；默认: message/appaction/other=eta，其余 21 类=xiaobu"
say "     content query --uri content://com.eta.xiaobu.bridge.settings"
say "  2) 检查无障碍绑定: dumpsys accessibility | grep -i 'Eta 小布桥接插件'"
say "  3) 检查小布 hook: logcat -d -s EtaXiaoBuBridge | grep -E 'loaded process=com.heytap.speechassist|hooked DataCenter.t|hooked y0'"
say "  4) 检查 Eta 侧 hook: logcat -d -s EtaXiaoBuBridge | grep -E 'installEta|eta receiver registered'"
say "  5) 小布发「打开微信」→ 应归小布原生（route cat=app owner=xiaobu）"
say "  6) 小布发「打开微信发信息给老婆」→ 应出现「已交给 Eta 处理：…」，弹 Eta 悬浮窗并自动填字发送"
say "     (日志: ACTION_ETA_EXEC sent / FILL_AND_SEND sent / VD_TEST launch / verified text in field / click send ok=true)"
say "  7) 屏蔽小布验收（转接后 logcat -d -s EtaXiaoBuBridge 应看到）:"
say "     route cat=message owner=eta → suppress xiaobu bean chatType=2 ... → finishThinking[suppress] FluidCardController.e0 invoked"
say "     若小布尝试外跳: block xiaobu startActivity pkg=...（或 openDeepLinkApp / startActivities / Instrumentation）"
say "     Eta 答完后: finishThinking[post-persona] FluidCardController.c0 invoked → collapseCard[post-persona] ..."
say "     注意: v0.3.3 在 Eta 接管窗口内会拦小布播报（日志 suppress xiaobu speech），窗口外小布正常朗读"
say "     若缺少以上日志或小布仍出卡片/自己打开 App/面板不收起，按 DEPLOY.md 第七节「屏蔽小布」排查。"
say "提示：Eta 进程若仍加载旧模块代码，请用户手动在最近任务划掉 Eta 后重新打开（不要强杀）。"
say "提示：部署完成前请在 LSPosed 管理器勾选作用域并启用模块。"
say "部署脚本执行结束。"
