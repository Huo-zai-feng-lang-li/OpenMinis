#!/bin/sh
# Minis CLI 验收脚本（FIXLIST v1 · 2026-12-13）
#
# 运行位置：Minis 沙箱 shell（/usr/local/bin/android-* 可执行），或
#           adb shell 内（若 stub/PATH 已就绪）。不要在 host 上跑。
#
#   sh cli-acceptance.sh            # 全部（会创建 1 个虚拟屏并在结束时释放）
#   sh cli-acceptance.sh --no-vd    # 跳过需要虚拟屏/写操作的用例
#
# 退出码：0 = 全部通过；1 = 有 FAIL。
#
# 注意：
#   - 不会执行 `display set` 写主屏；只验证其帮助/拒绝路径。
#   - 最多创建 1 个虚拟屏，结束 release；不触碰 user 999。

set -u

VD_TOOL=android-vd-cli
A11Y=android-a11y-cli
SHZ=android-shizuku-cli
PDD_PKG=com.xunmeng.pinduoduo
PDD_ACT=.ui.activity.MainFrameActivity
RUN_VD=1
[ "${1:-}" = "--no-vd" ] && RUN_VD=0

PASS=0
FAIL=0
VD_ID=""

say() { printf '%s\n' "$*"; }

check() {
    # check <name> <expected_exit> <actual_exit> <output>
    name=$1; want=$2; got=$3; out=$4
    if [ "$got" = "$want" ]; then
        PASS=$((PASS + 1))
        say "PASS  $name (exit=$got)"
    else
        FAIL=$((FAIL + 1))
        say "FAIL  $name (want exit=$want, got=$got)"
        printf '%s\n' "$out" | head -n 5 | sed 's/^/      /'
    fi
}

check_contains() {
    # check_contains <name> <needle> <output>
    name=$1; needle=$2; out=$3
    if printf '%s' "$out" | grep -q -- "$needle"; then
        PASS=$((PASS + 1)); say "PASS  $name"
    else
        FAIL=$((FAIL + 1)); say "FAIL  $name (missing: $needle)"
        printf '%s\n' "$out" | head -n 5 | sed 's/^/      /'
    fi
}

check_not_contains() {
    name=$1; needle=$2; out=$3
    if printf '%s' "$out" | grep -q -- "$needle"; then
        FAIL=$((FAIL + 1)); say "FAIL  $name (unexpected: $needle)"
    else
        PASS=$((PASS + 1)); say "PASS  $name"
    fi
}

say "== M11/M2: --help 无副作用 =="
out=$($SHZ display set --help 2>&1); rc=$?
check "display set --help exits 0" 0 "$rc" "$out"
check_contains "display set --help prints usage" "display set" "$out"
out=$($SHZ device usage --help 2>&1); rc=$?
check "device usage --help exits 0" 0 "$rc" "$out"

say "== M2: 主屏写保护 =="
out=$($SHZ display set --width 1080 --height 2400 2>&1); rc=$?
check "display set without --force refused" 2 "$rc" "$out"
check_contains "refusal names --force" "--force" "$out"

say "== B1: activity start 参数与错误 =="
out=$($SHZ activity start --help 2>&1); rc=$?
check "activity start --help exits 0" 0 "$rc" "$out"
check_not_contains "help has no 'No intent supplied'" "No intent supplied" "$out"
out=$($SHZ activity start 2>&1); rc=$?
check "activity start without intent exits 2" 2 "$rc" "$out"
check_not_contains "error has no Java frames" "	at " "$out"

say "== M3: 参数校验 =="
out=$($SHZ input tap 1112 1244 --display 9999 2>&1); rc=$?
check "input tap --display 9999 exits 2" 2 "$rc" "$out"
check_contains "unknown display error code" "DISPLAY_NOT_FOUND" "$out"
out=$($SHZ input tap 100 100 --bogusflag 2>&1); rc=$?
check "unknown flag exits 2" 2 "$rc" "$out"
out=$($SHZ device info --user 9999 2>&1); rc=$?
check "unknown user exits 2" 2 "$rc" "$out"

say "== M6/M5: activity top / network stats =="
out=$($SHZ activity top 2>&1); rc=$?
say "  activity top -> exit=$rc: $(printf '%s' "$out" | head -c 200)"
if printf '%s' "$out" | grep -q '"packageName"'; then
    PASS=$((PASS + 1)); say "PASS  activity top returns a package"
else
    say "SKIP  activity top (no foreground app; NOT_FOUND is acceptable)"
fi
out=$($SHZ network stats "$PDD_PKG" 2>&1); rc=$?
if printf '%s' "$out" | grep -q '"uid": *0'; then
    FAIL=$((FAIL + 1)); say "FAIL  network stats resolved uid 0"
elif printf '%s' "$out" | grep -q '"uid"'; then
    PASS=$((PASS + 1)); say "PASS  network stats resolved a non-zero uid"
else
    say "SKIP  network stats ($PDD_PKG not installed?)"
fi

say "== M7/M9/M10: a11y 边界与帮助 =="
out=$($A11Y ui dump --display 9999 2>&1); rc=$?
check "ui dump --display 9999 exits 2" 2 "$rc" "$out"
out=$($A11Y ui find --display 0 2>&1); rc=$?
check "ui find without query exits 2" 2 "$rc" "$out"
out=$($A11Y ui --help 2>&1); rc=$?
check "ui --help exits 0" 0 "$rc" "$out"
check_contains "ui --help lists dump" "ui dump" "$out"
check_contains "ui --help lists screenshot" "ui screenshot" "$out"
out=$($A11Y tap xy 99999 99999 --display 0 2>&1); rc=$?
check "tap xy out of bounds exits 2" 2 "$rc" "$out"
out=$($A11Y wait stable --display 9999 --timeout 500 2>&1); rc=$?
check "wait stable unknown display exits 2" 2 "$rc" "$out"
out=$($A11Y dialog detect --display 9999 2>&1); rc=$?
check "dialog detect unknown display exits 2" 2 "$rc" "$out"
out=$($A11Y service ping 2>&1); rc=$?
if [ "$rc" = "0" ]; then
    check_contains "service ping is JSON" '"ok"' "$out"
else
    say "SKIP  service ping (service off, exit=$rc)"
fi

say "== M12: event watch 有界 =="
out=$($A11Y event watch --timeout 2000 2>&1); rc=$?
check "event watch --timeout exits 0" 0 "$rc" "$out"
check_contains "event watch returns envelope" '"timedOut"' "$out"

if [ "$RUN_VD" = "1" ]; then
    say "== B3/B4/M1/MINOR⑨⑩: vd =="
    out=$($VD_TOOL create --w 100 --h 100 2>&1); rc=$?
    check "create 100x100 still INVALID_ARGS" 2 "$rc" "$out"
    check_contains "small size code" "INVALID_ARGS" "$out"
    out=$($VD_TOOL create --w 40000 --h 10000 2>&1); rc=$?
    check "create 40000x10000 rejected" 2 "$rc" "$out"
    out=$($VD_TOOL create --dpi 100 2>&1); rc=$?
    check "create --dpi 100 rejected" 2 "$rc" "$out"

    out=$($VD_TOOL create 2>&1); rc=$?
    say "  create -> exit=$rc: $(printf '%s' "$out" | head -c 240)"
    VD_ID=$(printf '%s' "$out" | sed -n 's/.*"displayId": *\([0-9][0-9]*\).*/\1/p' | head -n 1)
    if [ "$rc" != "0" ]; then
        check_contains "create failure is SHELL_CREATION_FAILED or CAPACITY" "SHELL_CREATION_FAILED\|CAPACITY" "$out"
    elif printf '%s' "$out" | grep -q '"displayGroupId": *-'; then
        FAIL=$((FAIL + 1)); say "FAIL  create returned a non-private displayGroupId"
    else
        PASS=$((PASS + 1)); say "PASS  create returned displayId=$VD_ID with a private group"
    fi

    if [ -n "$VD_ID" ]; then
        out=$($VD_TOOL selfcheck "$VD_ID" 2>&1); rc=$?
        check "selfcheck exits 0" 0 "$rc" "$out"
        out=$($VD_TOOL release "$VD_ID" 2>&1); rc=$?
        check "first release exits 0" 0 "$rc" "$out"
        out=$($VD_TOOL release "$VD_ID" 2>&1); rc=$?
        check "second release is idempotent (exit 0)" 0 "$rc" "$out"
        check_contains "second release reports alreadyReleased" '"alreadyReleased"' "$out"
    fi
    out=$($VD_TOOL shot 9999 2>&1); rc=$?
    check "shot 9999 still VD_NOT_FOUND (exit 1)" 1 "$rc" "$out"
fi

say "== MINOR: 输出形态 =="
out=$(android-device info 2>&1); rc=$?
check "device info exits 0" 0 "$rc" "$out"
check_contains "device info has ok:true" '"ok": *true' "$out"
out=$(android-photos --max -5 2>&1); rc=$?
check "photos --max -5 exits 2" 2 "$rc" "$out"
out=$(minis-model-use search zzz-no-such-model 2>&1); rc=$?
check "model search exits 0" 0 "$rc" "$out"
check_contains "empty search hint names the query" "No model matches" "$out"
out=$(minis-config get models --filter zzz-nothing 2>&1); rc=$?
if [ "$rc" = "0" ]; then
    check_contains "config filter returns pagination" '"pagination"' "$out"
fi

say ""
say "TOTAL: PASS=$PASS FAIL=$FAIL"
[ "$FAIL" = "0" ] || exit 1
exit 0
