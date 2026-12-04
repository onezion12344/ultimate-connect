#!/bin/bash
# JVM tests for Android classes that do not touch the framework at runtime
# (OTA version comparison, hashing). Runs on the host, no device needed.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
JAR=$(ls /opt/homebrew/share/android-commandlinetools/platforms/android-*/android.jar 2>/dev/null | tail -1)
[ -n "$JAR" ] || { echo "android.jar not found"; exit 1; }

# Agents coordinating a shared build can set SKIP_BUILD=1; the compiled
# classes from the last build are enough for this host test.
if [ ! -f "$ROOT/build/PhoneClip.apk" ] && [ "${SKIP_BUILD:-0}" != "1" ]; then
  "$ROOT/build.sh" "$ROOT/build/PhoneClip.apk" >/dev/null
fi

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
mkdir -p "$T/ai/onezion/phoneclip"
cat > "$T/ai/onezion/phoneclip/LogicTest.java" <<'JAVA'
package ai.onezion.phoneclip;

public class LogicTest {
    static int pass, fail;
    static void check(String n, boolean c) {
        (c ? System.out : System.err).println((c ? "PASS  " : "FAIL  ") + n);
        if (c) pass++; else fail++;
    }
    public static void main(String[] a) {
        check("v1.4.17 > 1.4.16", Update.isNewer("v1.4.17", "1.4.16"));
        check("1.4.16 not newer than 1.4.17", !Update.isNewer("1.4.16", "1.4.17"));
        check("equal is not newer", !Update.isNewer("v1.4.17", "1.4.17"));
        check("1.4.9 < 1.4.10 numeric", !Update.isNewer("1.4.9", "1.4.10"));
        check("1.10 > 1.9", Update.isNewer("v1.10", "1.9"));
        check("suffix ignored", Update.isNewer("v1.4.17-beta", "1.4.16"));
        String h = Media.sha1("hello".getBytes());
        check("sha1 is 40 hex", h.length() == 40 && h.matches("[0-9a-f]{40}"));
        check("sha1 deterministic", h.equals(Media.sha1("hello".getBytes())));
        check("sha1 differs", !h.equals(Media.sha1("hellp".getBytes())));
        // SMS verification-code extraction (pure; notification text never leaves the call).
        check("提取中文验证码",
              "123456".equals(SmsCode.extract("【某银行】验证码 123456，5 分钟内有效")));
        check("提取英文验证码",
              "987654".equals(SmsCode.extract("Your verification code is 987654")));
        check("取关键词后的第一个码",
              "4321".equals(SmsCode.extract("验证码 4321，订单 9999")));
        check("无关数字不提取", SmsCode.extract("明天 2026 年见") == null);
        check("3 位不提取", SmsCode.extract("验证码 123") == null);
        check("9 位不提取", SmsCode.extract("验证码 123456789") == null);
        check("null 安全", SmsCode.extract(null) == null);
        check("空串安全", SmsCode.extract("") == null);
        check("4 位可提取", "1234".equals(SmsCode.extract("验证码 1234")));
        check("8 位可提取", "12345678".equals(SmsCode.extract("验证码 12345678")));
        check("passcode 关键词", "5678".equals(SmsCode.extract("Your passcode: 5678")));
        check("关键词之前的码", "2468".equals(SmsCode.extract("2468 is your security code")));
        check("OTP 大写关键词", "1357".equals(SmsCode.extract("Your OTP is 1357")));
        // Ruling 1: 「取关键词后的第一个码」 is precedence, not window order —
        // a card suffix before the keyword must not beat the code after it.
        check("尾号前缀不抢验证码",
              "5678".equals(SmsCode.extract("您尾号1234的储蓄卡验证码为5678")));
        check("英文尾号前缀不抢验证码",
              "5678".equals(SmsCode.extract(
                      "Your card ending 1234 has verification code 5678")));
        check("电话号段不当作验证码",
              SmsCode.extract("验证码已发送，客服电话 400-123-4567") == null);
        check("验证码消息不进入 wiki",
              SmsCode.isVerification("【某银行】验证码 123456，5 分钟内有效"));
        check("普通消息可进入 wiki", !SmsCode.isVerification("明天见"));
        check("null 不视为验证码", !SmsCode.isVerification(null));
        check("日期不当作验证码",
              SmsCode.extract("验证码有效期至 2026-12-02") == null);
        check("字母紧邻不当作验证码",
              SmsCode.extract("验证码已发送，订单号 AB12345678") == null);
        // Sender allowlist (plan Task 3's isMessaging, kept pure for host tests).
        check("允许 sms 包", SmsCode.isMessaging("com.android.mms"));
        check("允许 google messaging 包",
              SmsCode.isMessaging("com.google.android.apps.messaging"));
        check("允许 shell（自测来源）", SmsCode.isMessaging("com.android.shell"));
        check("拒绝无关包", !SmsCode.isMessaging("com.android.email"));
        check("拒绝 null 包", !SmsCode.isMessaging(null));
        // Output shape guard (Mac endpoint rejects anything but 4-8 digits).
        check("形状: 4 位", SmsCode.isCode("1234"));
        check("形状: 8 位", SmsCode.isCode("12345678"));
        check("形状: 3 位拒绝", !SmsCode.isCode("123"));
        check("形状: 9 位拒绝", !SmsCode.isCode("123456789"));
        check("形状: 非数字拒绝", !SmsCode.isCode("12a4"));
        check("形状: null 拒绝", !SmsCode.isCode(null));
        // Expiry window (CodeVault.latest: entry is fresh while at >= now - maxAge).
        check("有效期: 正好在截止点仍有效", SmsCode.isFresh(1000, 1600, 600));
        check("有效期: 超过窗口失效", !SmsCode.isFresh(999, 1600, 600));
        check("有效期: 未来时间有效", SmsCode.isFresh(1700, 1600, 600));
        // Dedupe (CodeStore.add: same code within 60 s is refused).
        check("去重: 60 秒内同码", SmsCode.isDuplicate("1234", 1059, "1234", 1000));
        check("去重: 正好 60 秒算新码", !SmsCode.isDuplicate("1234", 1060, "1234", 1000));
        check("去重: 不同码不算重复", !SmsCode.isDuplicate("1234", 1001, "5678", 1000));
        check("去重: null 码不算重复", !SmsCode.isDuplicate(null, 1000, null, 999));
        // Same-second photos: DATE_ADDED has second granularity, so the row id
        // must break ties or a burst photo is skipped forever.
        check("photo: newer second is new", Media.isNew(101, 1, 100, 9));
        check("photo: same second, higher id is new", Media.isNew(100, 10, 100, 9));
        check("photo: same second, same id is old", !Media.isNew(100, 9, 100, 9));
        check("photo: same second, lower id is old", !Media.isNew(100, 8, 100, 9));
        check("photo: older second is old", !Media.isNew(99, 50, 100, 9));
        check("photo: force scan (since -1) takes anything", Media.isNew(0, 1, -1, 0));
        // Poll self-healing: the runtime cache staleness rule (Devices).
        check("runtime: no cache never schedules a refresh",
                !Devices.runtimeNeedsRefresh(false, 0, false));
        check("runtime: fresh cache needs no refresh",
                !Devices.runtimeNeedsRefresh(true, 0, false));
        check("runtime: stale cache schedules a refresh",
                Devices.runtimeNeedsRefresh(true, Devices.RUNTIME_TTL_MS, false));
        check("runtime: fresh-but-aging cache inside TTL stays",
                !Devices.runtimeNeedsRefresh(true, Devices.RUNTIME_TTL_MS - 1, false));
        check("runtime: refresh already in flight is not duplicated",
                !Devices.runtimeNeedsRefresh(true, Devices.RUNTIME_TTL_MS * 10, true));
        // Owner presence: the state rule is pure and lives on the host.
        check("presence: screen on + unlocked is busy",
                "busy".equals(Devices.presenceState(true, false)));
        check("presence: screen off is idle even when unlocked",
                "idle".equals(Devices.presenceState(false, false)));
        check("presence: lock screen is idle even when interactive",
                "idle".equals(Devices.presenceState(true, true)));
        check("presence: params shape", "presence=busy&presence_since=1700000000"
                .equals(Devices.presenceParams(new String[] {"busy", "1700000000"})));
        System.out.println("RESULT: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
JAVA

UPD=$(find "$ROOT/build/gradle/intermediates/javac" \
  -path "*/ai/onezion/phoneclip/Update.class" | head -1)
[ -n "$UPD" ] || { echo "compiled app classes not found"; exit 1; }
CLASSES="${UPD%/ai/onezion/phoneclip/Update.class}"

# SmsCode is pure Java and may not be in the last APK build yet, so compile it
# from source here instead of requiring ./build.sh.
javac --release 17 -cp "$JAR:$CLASSES" -d "$T" \
  "$ROOT/src/ai/onezion/phoneclip/SmsCode.java" \
  "$T/ai/onezion/phoneclip/LogicTest.java"
java -cp "$JAR:$T:$CLASSES" ai.onezion.phoneclip.LogicTest
