#!/bin/bash
# Host JVM test for NotificationFeed (the notification-feed admission rules and
# the 50-entry ring). Pure Java: NotificationFeed and SmsCode compile with no
# android.jar on the classpath, which also proves they import nothing from android.*.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
SRC="$ROOT/src/ai/onezion/phoneclip"

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
mkdir -p "$T/src/ai/onezion/phoneclip"
cat > "$T/src/ai/onezion/phoneclip/NotificationFeedTest.java" <<'JAVA'
package ai.onezion.phoneclip;

import java.util.List;

public class NotificationFeedTest {
    static int pass, fail;
    static void check(String n, boolean c) {
        (c ? System.out : System.err).println((c ? "PASS  " : "FAIL  ") + n);
        if (c) pass++; else fail++;
    }
    static String rep(char c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }
    static NotificationFeed.Entry admit(String pkg, String title, String text) {
        return NotificationFeed.admit(pkg, "App", title, text, 1000L, false);
    }

    public static void main(String[] a) {
        // a. system, own and ongoing
        check("a: ongoing is dropped",
                NotificationFeed.admit("com.example.news", "News", "t", "x", 1L, true) == null);
        check("a: own package is dropped",
                admit("ai.onezion.phoneclip", "t", "x") == null);
        check("a: android* is dropped", admit("android", "t", "x") == null);
        check("a: com.android.systemui is dropped",
                admit("com.android.systemui", "t", "x") == null);
        check("a: null package is dropped", admit(null, "t", "x") == null);
        check("a: an ordinary app is kept", admit("com.example.news", "Headline", "Body") != null);

        // b. verification codes
        check("b: 'Your code is 482913' is dropped",
                admit("com.example.bank", "Bank", "Your code is 482913") == null);
        check("b: a code in the title drops the entry",
                admit("com.example.bank", "验证码 123456", "see app") == null);
        check("b: a code in a messaging app is dropped, not kept bare",
                admit("com.google.android.apps.messaging", "Bank", "Your code is 482913") == null);
        check("b: a code in WeChat is dropped, not kept bare",
                admit("com.tencent.mm", "Bank", "验证码 654321") == null);

        // c. messaging and social apps
        NotificationFeed.Entry wx = NotificationFeed.admit("com.tencent.mm", "WeChat",
                "Alice", "see you at 7", 4242L, false);
        check("c: WeChat entry is kept", wx != null);
        check("c: WeChat keeps no title", wx != null && wx.title == null);
        check("c: WeChat keeps no text", wx != null && wx.text == null);
        check("c: WeChat keeps app, pkg and time",
                wx != null && "WeChat".equals(wx.app) && "com.tencent.mm".equals(wx.pkg)
                        && wx.at == 4242L);
        String[] chat = {"com.tencent.mobileqq", "org.telegram.messenger", "com.whatsapp",
                "com.discord", "jp.naver.line.android", "com.facebook.orca"};
        boolean allBare = true;
        for (String p : chat) {
            NotificationFeed.Entry e = admit(p, "Bob", "hello");
            if (e == null || e.title != null || e.text != null) allBare = false;
        }
        check("c: every listed chat package is stripped", allBare);
        NotificationFeed.Entry sms = admit("com.google.android.apps.messaging", "Mum", "call me");
        check("c: SMS apps are stripped (SmsCode.isMessaging)",
                sms != null && sms.title == null && sms.text == null);

        // d. cap and mask
        NotificationFeed.Entry order = admit("com.example.shop", "Shop", "Order 12345678 shipped");
        check("d: 'Order 12345678 shipped' becomes 'Order #### shipped'",
                order != null && "Order #### shipped".equals(order.text));
        NotificationFeed.Entry shortNum = admit("com.example.shop", "Shop", "Gate 12 at 7 pm, row 345");
        check("d: runs of 3 digits or fewer are left alone",
                shortNum != null && "Gate 12 at 7 pm, row 345".equals(shortNum.text));
        NotificationFeed.Entry longText = admit("com.example.news", "Headline", rep('x', 300));
        check("d: a 300-char text is cut to 200",
                longText != null && longText.text.length() == 200);
        NotificationFeed.Entry longTitle = admit("com.example.news", rep('y', 300), "body");
        check("d: a 300-char title is cut to 80",
                longTitle != null && longTitle.title.length() == 80);
        NotificationFeed.Entry digitsTitle = admit("com.example.shop", "Ref 998877", "ok");
        check("d: digits are masked in the title too",
                digitsTitle != null && "Ref ####".equals(digitsTitle.title));
        NotificationFeed.Entry nulls = admit("com.example.news", null, null);
        check("d: null title and text become empty, not null",
                nulls != null && "".equals(nulls.title) && "".equals(nulls.text));

        // ring
        NotificationFeed feed = new NotificationFeed();
        for (int i = 0; i < 80; i++) {
            feed.add(NotificationFeed.admit("com.example.news", "News", "t" + i, "x", i, false));
        }
        List<NotificationFeed.Entry> all = feed.recent(1000);
        check("ring: limit above 50 is clamped, only 50 are kept", all.size() == 50);
        check("ring: newest first", all.get(0).at == 79L);
        check("ring: oldest kept is the 31st posted", all.get(49).at == 30L);
        check("ring: limit 3 returns 3", feed.recent(3).size() == 3);
        check("ring: limit 0 is clamped up to 1", feed.recent(0).size() == 1);
        feed.add(null);
        check("ring: add(null) is ignored", feed.recent(50).size() == 50);
        feed.clear();
        check("ring: clear empties it", feed.recent(50).isEmpty());
        check("shared() is one process-wide instance",
                NotificationFeed.shared() == NotificationFeed.shared());

        System.out.println("notification_feed_test: " + pass + "/" + (pass + fail) + " passed");
        if (fail > 0) System.exit(1);
    }
}
JAVA

javac --release 17 -d "$T/out" \
  "$SRC/NotificationFeed.java" "$SRC/SmsCode.java" \
  "$T/src/ai/onezion/phoneclip/NotificationFeedTest.java"
java -cp "$T/out" ai.onezion.phoneclip.NotificationFeedTest
