#!/usr/bin/env python3
"""Focused host tests for the three-tab Connect UI slice.

Two labelled kinds of check:
  [STATIC]    source/menu guards read the real MainActivity.java and
              res/menu/nav_main.xml; no Android runtime involved.
  [HOST-PURE] the pure tab-normalisation logic is extracted verbatim from
              MainActivity.java, compiled with javac and executed.

Run: python3 tests/nav_ui_test.py
"""

import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ACTIVITY = ROOT / "src/ai/onezion/phoneclip/MainActivity.java"
MENU = ROOT / "res/menu/nav_main.xml"
ANDROID = "{http://schemas.android.com/apk/res/android}"

passed = 0
failed = 0


def check(name, condition, detail=""):
    global passed, failed
    if condition:
        passed += 1
        print(f"PASS  {name}")
    else:
        failed += 1
        print(f"FAIL  {name}" + (f"  ({detail})" if detail else ""))


def section(source, start, end):
    """Return the text between the first `start` and the next `end`."""
    i = source.find(start)
    if i < 0:
        return ""
    j = source.find(end, i + len(start))
    if j < 0:
        return source[i:]
    return source[i:j]


def method(source, name):
    """Extract a Java method body by brace matching from its declaration."""
    m = re.search(r"(?:private|static|protected|public)[^\n;{}]*\b"
                  + re.escape(name) + r"\s*\([^)]*\)\s*\{", source)
    if not m:
        return ""
    depth = 0
    for pos in range(m.end() - 1, len(source)):
        if source[pos] == "{":
            depth += 1
        elif source[pos] == "}":
            depth -= 1
            if depth == 0:
                return source[m.start():pos + 1]
    return ""


def run_java(prefix, files, main_class):
    """Compile {relative_path: source} with javac, run main_class, and fold its
    PASS/FAIL lines into the counters. Used by the [HOST-PURE] blocks."""
    global passed, failed
    tmp = Path(tempfile.mkdtemp(prefix="nav-ui-test-"))
    try:
        paths = []
        for name, text in files.items():
            p = tmp / name
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(text, encoding="utf-8")
            paths.append(str(p))
        javac = shutil.which("javac")
        java = shutil.which("java")
        if not javac or not java:
            check(f"[HOST-PURE] {prefix}: javac/java available", False)
            return
        build = subprocess.run([javac, "-d", str(tmp), *paths],
                               capture_output=True, text=True)
        if build.returncode != 0:
            check(f"[HOST-PURE] {prefix}: compiles", False,
                  build.stderr.strip()[:300])
            return
        check(f"[HOST-PURE] {prefix}: compiles", True)
        run = subprocess.run([java, "-cp", str(tmp), main_class],
                             capture_output=True, text=True)
        for line in [ln for ln in run.stdout.splitlines() if ln.strip()]:
            if line.startswith("PASS"):
                passed += 1
            else:
                failed += 1
            print(line.replace("PASS  ", "PASS  [HOST-PURE] ")
                      .replace("FAIL  ", "FAIL  [HOST-PURE] "))
        if run.returncode != 0:
            print(run.stderr.strip()[:400])
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def main():
    global passed, failed
    source = ACTIVITY.read_text(encoding="utf-8")
    menu_text = MENU.read_text(encoding="utf-8")

    # ---- menu: exactly 设备, 发送, 插件 in that order --------------------
    try:
        root = ET.fromstring(menu_text)
        items = list(root.findall("item"))
    except ET.ParseError as exc:
        items = []
        print(f"FAIL  [STATIC] nav_main.xml parses  ({exc})")
        failed += 1

    ids = [item.get(f"{ANDROID}id", "") for item in items]
    titles = [item.get(f"{ANDROID}title", "") for item in items]
    icons = [item.get(f"{ANDROID}icon", "") for item in items]

    check("[STATIC] nav menu has exactly three items", len(items) == 3,
          f"got {len(items)}")
    check("[STATIC] nav ids are connect/send/plugins in order",
          ids == ["@+id/tab_connect", "@+id/tab_send", "@+id/tab_plugins"],
          f"got {ids}")
    check("[STATIC] nav titles are 设备/发送/插件 in order",
          titles == ["设备", "发送", "插件"], f"got {titles}")
    check("[STATIC] every nav item has an icon", all(icons), f"got {icons}")

    # ---- removed tab resources and references ---------------------------
    for old in ("tab_photos", "tab_recorder", "tab_files"):
        check(f"[STATIC] no R.id.{old} reference survives",
              old not in source and old not in menu_text)
    check("[STATIC] plugins icon drawable exists",
          (ROOT / "res/drawable/ic_nav_plugins.xml").is_file())

    # ---- tab index constants and pure normalization ---------------------
    constants = dict(re.findall(
        r"private static final int (TAB_[A-Z_]+)\s*=\s*(\d+);", source))
    check("[STATIC] TAB_DEVICES is 0", constants.get("TAB_DEVICES") == "0",
          str(constants))
    check("[STATIC] TAB_SEND is 1", constants.get("TAB_SEND") == "1",
          str(constants))
    check("[STATIC] TAB_PLUGINS is 2", constants.get("TAB_PLUGINS") == "2",
          str(constants))
    check("[STATIC] TAB_COUNT is 3", constants.get("TAB_COUNT") == "3",
          str(constants))

    # ---- device tab is connection-focused -------------------------------
    show_tab = method(source, "showTab")
    tab_view = method(source, "tabView")
    devices_case = section(tab_view, "case TAB_DEVICES:", "case TAB_SEND:")
    send_case = section(tab_view, "case TAB_SEND:", "default:")
    plugins_case = section(tab_view, "default:", "return scroll;")

    check("[STATIC] showTab maps tab_send to TAB_SEND",
          "tab_send" in show_tab and "TAB_SEND" in show_tab)
    check("[STATIC] showTab maps tab_plugins to TAB_PLUGINS",
          "tab_plugins" in show_tab and "TAB_PLUGINS" in show_tab)
    check("[STATIC] devices tab keeps self/others/connection cards",
          all(k in devices_case for k in
              ("selfDeviceCard", "otherDevicesCard", "connectionSettingsCard")))
    check("[STATIC] devices tab no longer hosts inference or remote control",
          devices_case != "" and "inferenceCard" not in devices_case
          and "remoteControlCard" not in devices_case)

    # ---- send tab: existing actions first, then subgroups --------------
    check("[STATIC] send tab starts with existing send card",
          send_case.strip().startswith("col.addView(sendCard())")
          or "col.addView(sendCard());" in send_case.split("collapsibleGroup")[0])
    for group in ("照片", "录音", "文件"):
        check(f"[STATIC] send tab exposes collapsible {group} subgroup",
              re.search(r'collapsibleGroup\(\s*"' + group + r'"', send_case))
    check("[STATIC] send subgroups reuse existing cards",
          all(k in send_case for k in
              ("syncCard", "photosCard", "recorderCard", "filesCard")))
    check("[STATIC] files subgroup defers card creation until first expand",
          re.search(r'collapsibleGroup\(\s*"文件"\s*,\s*\(\)\s*->\s*filesCard\(\)\s*\)',
                    send_case) is not None)
    eager = re.sub(r'collapsibleGroup\(\s*"文件"\s*,\s*\(\)\s*->\s*filesCard\(\)\s*\)',
                   "", send_case)
    check("[STATIC] files card is not built eagerly in the send tab",
          "filesCard" not in eager and "listFiles()" not in send_case)
    lazy_impl = source.find("lazyChild")
    lazy_section = source[lazy_impl:lazy_impl + 2000] if lazy_impl >= 0 else ""
    check("[STATIC] collapsible group caches the lazy child on first expand",
          "lazyChild.get()" in lazy_section
          and "body.getChildCount() == 0" in lazy_section)
    files_card = method(source, "filesCard")
    check("[STATIC] files card still lists the directory when created",
          "listFiles()" in files_card)

    # ---- plugins tab: existing entry points and moved settings ---------
    plugins_card = method(source, "pluginsCard")
    check("[STATIC] plugins tab opens FeatureCenter/ShortCuts",
          plugins_card != "" and "FeatureCenter.show(this)" in plugins_card)
    check("[STATIC] plugins tab opens Screen Activity",
          plugins_card != ""
          and "ScreenActivityPluginDialog.show(this)" in plugins_card)
    check("[STATIC] plugins card uses plain user-facing labels",
          '"插件中心"' in plugins_card
          and "管理已安装的插件和权限" in plugins_card
          and "只显示本机使用统计，默认关闭" in plugins_card)
    check("[STATIC] plugins card drops internal vocabulary",
          "插件中心 · FeatureCenter" not in plugins_card
          and "现有入口" not in plugins_card
          and "只读元数据" not in plugins_card)
    check("[STATIC] plugins tab hosts inference and remote control",
          plugins_case != "" and "inferenceCard" in plugins_case
          and "remoteControlCard" in plugins_case)

    # ---- saved state ----------------------------------------------------
    create = method(source, "onCreate")
    save = method(source, "onSaveInstanceState")
    check("[STATIC] onCreate reads saved tab with devices fallback",
          re.search(r"getInt\(\s*STATE_TAB\s*,\s*TAB_DEVICES\s*\)", create))
    check("[STATIC] onCreate normalises the restored tab",
          "normalizeTab" in create)
    check("[STATIC] onSaveInstanceState stores currentTab",
          re.search(r"putInt\(\s*STATE_TAB\s*,\s*currentTab\s*\)", save))
    tab_id = method(source, "tabId")
    check("[STATIC] tabId maps TAB_SEND to tab_send",
          re.search(r"TAB_SEND\)\s*return R\.id\.tab_send", tab_id) is not None)
    check("[STATIC] tabId maps TAB_PLUGINS to tab_plugins",
          re.search(r"TAB_PLUGINS\)\s*return R\.id\.tab_plugins", tab_id) is not None)
    check("[STATIC] devices view is built before restore selection",
          create.find("viewFor(TAB_DEVICES)") >= 0
          and 0 <= create.find("viewFor(TAB_DEVICES)") < create.find("selectTab(initialTab)"))

    # ---- timers and predictive back ------------------------------------
    infer_ticker = method(source, "updateInferTicker")
    device_tick = method(source, "deviceTick") or source
    back = method(source, "installBackHandler")
    check("[STATIC] inference ticker runs only on plugins tab",
          "currentTab == TAB_PLUGINS" in infer_ticker)
    check("[STATIC] device ticker runs only on devices tab",
          "currentTab == TAB_DEVICES" in device_tick)
    check("[STATIC] predictive back targets devices tab",
          "index != TAB_DEVICES" in show_tab
          and "R.id.tab_connect" in back)

    # ---- file row: explicit confirmation, directory only navigates -----
    list_files = method(source, "listFiles")
    confirm = method(source, "confirmSendFile")
    send_file = method(source, "sendFileToMac")
    click = section(list_files, "t.setOnClickListener", "t.setOnLongClickListener")
    check("[STATIC] directory tap only navigates",
          "if (f.isDirectory()) { fileDir = f; listFiles(); }" in list_files)
    check("[STATIC] file tap opens confirmation, not immediate send",
          "confirmSendFile(f)" in click and "sendFileToMac(f)" not in click)
    check("[STATIC] confirmation shows file name and destination",
          "f.getName()" in confirm and "Config.server(this)" in confirm)
    check("[STATIC] confirmation pins target server at open time",
          re.search(r"String server = Config\.server\(this\)\.trim\(\);", confirm)
          is not None)
    check("[STATIC] confirmation refuses/re-confirms if target changed",
          re.search(r"!Config\.server\(this\)\.trim\(\)\.equals\(server\)", confirm)
          is not None and "confirmSendFile(f)" in confirm)
    check("[STATIC] confirmation offers cancel and explicit send",
          '"取消"' in confirm and '"发送"' in confirm
          and "sendFileToMac(f)" in confirm)
    check("[STATIC] real send path payload unchanged",
          all(k in send_file for k in
              ('"action"', '"offer"', '"paths"', '"mimes"', "getAbsolutePath()")))
    check("[STATIC] submit toast does not claim delivery",
          "已提交发送" in send_file and "已发送" not in send_file)

    # ---- adaptive navigation: bottom bar or rail ------------------------
    nav_mode = method(source, "navMode")
    install_nav = method(source, "installNav")
    build_ui = method(source, "buildUi")
    update_divider = method(source, "updateDivider")
    refresh = method(source, "refresh")
    check("[STATIC] navMode pure function exists", nav_mode != "")
    check("[STATIC] navMode threshold is width<600 and height>=480",
          "widthDp < 600" in nav_mode and "heightDp >= 480" in nav_mode)
    check("[STATIC] NavigationRailView is used",
          "com.google.android.material.navigationrail.NavigationRailView" in source)
    check("[STATIC] rail uses Widget.Material3Expressive.NavigationRailView",
          "Widget_Material3Expressive_NavigationRailView" in source)
    check("[STATIC] toolbar logo is gone", "setLogo(" not in source)
    check("[STATIC] nav mode is computed from the configuration",
          "screenWidthDp" in build_ui and "screenHeightDp" in build_ui
          and "navMode(" in build_ui)
    check("[STATIC] both navs install the same menu and showTab path",
          "inflateMenu(R.menu.nav_main)" in install_nav
          and "showTab" in install_nav)
    check("[STATIC] rail mode builds a horizontal root",
          "LinearLayout.HORIZONTAL" in build_ui)
    check("[STATIC] rail takes the start inset",
          "rail.setPadding(" in build_ui and "displayCutout" in build_ui)
    check("[STATIC] content column takes the end inset",
          "column.setPadding(0, 0, endInset, bottomInset)" in build_ui)
    check("[STATIC] rail mode respects the bottom system inset",
          "int bottomInset = Math.max(bars.bottom, cut.bottom)" in build_ui
          and "rail.setPadding(startInset, topInset, 0, bottomInset)"
          in build_ui)
    check("[STATIC] bottom toolbar keeps a 64 dp minimum",
          "setMinimumHeight(dp(64))" in build_ui)
    check("[STATIC] top bar height is content plus inset",
          "barLp.height = dp(64) + bars.top" in build_ui
          and "barLp.height = dp(48) + topInset" in build_ui)
    check("[STATIC] minimum height stays the content height",
          "setMinimumHeight(dp(64) + bars.top)" not in source
          and "setMinimumHeight(dp(48) + topInset)" not in source)
    check("[STATIC] toolbar divider is a 1 dp outline line",
          "toolbarDivider" in build_ui and "color(BORDER)" in build_ui
          and "dp(1)" in build_ui)
    check("[STATIC] divider follows the current tab scroll",
          "getScrollY() > 0" in update_divider
          and "updateDivider()" in show_tab)
    check("[STATIC] tab scroll views report to the divider",
          "setOnScrollChangeListener" in tab_view)
    check("[STATIC] rail status is a trailing label",
          "toolbarStatusView" in build_ui
          and "toolbarStatusView.setText" in refresh)
    check("[STATIC] bottom mode keeps the status subtitle",
          "toolbar.setSubtitle" in refresh)
    check("[STATIC] tab content width is measured at layout time",
          "class PaneLayout" in source and "new PaneLayout(" in tab_view
          and "columnWidthPx(" in source)
    check("[STATIC] no assumed rail width remains",
          "RAIL_WIDTH_DP" not in source)
    check("[STATIC] rail status is an END-gravity toolbar child",
          "Toolbar.LayoutParams" in build_ui
          and "Gravity.END | Gravity.CENTER_VERTICAL" in build_ui)
    check("[STATIC] title aligns with the measured content column",
          "setContentInsetsRelative" in method(source, "alignTitleToColumn")
          and "columnWidthPx(" in method(source, "alignTitleToColumn"))

    # ---- surfaces, colour and shared rows ------------------------------
    card_method = method(source, "card")
    section_title = method(source, "sectionTitle")
    row_base = method(source, "rowBase")
    row_card = method(source, "rowCard")
    row_divider = method(source, "rowDivider")
    chev = method(source, "chevron")
    rotate = method(source, "rotateChevron")
    text_link = method(source, "textLink")
    check("[STATIC] card takes no accent argument",
          re.search(r"private Card card\s*\(\s*\)", source) is not None)
    check("[STATIC] card draws no stroke",
          "setStrokeWidth(0)" in card_method
          and "setStrokeColor" not in card_method)
    check("[STATIC] no accent stroke remains", "setStrokeColor" not in source)
    check("[STATIC] section title is TitleMedium in onSurface",
          "TextAppearance_Material3_TitleMedium" in section_title
          and "color(TEXT)" in section_title
          and "GOLD" not in section_title
          and "colorPrimary" not in section_title)
    check("[STATIC] triangle chevrons are gone",
          "▸" not in source and "▾" not in source)
    check("[STATIC] one chevron glyph at 22 sp",
          '"›"' in chev and "22" in chev)
    check("[STATIC] expandable chevrons rotate 90 degrees",
          "rotation(" in rotate and "90f" in rotate and "150" in rotate)
    check("[STATIC] rows share a 56 dp minimum and 16 dp inset",
          "setMinimumHeight(dp(56))" in row_base
          and "setPadding(dp(16)" in row_base)
    row_pad = re.search(r"setPadding\(dp\((\d+)\)", row_base)
    card_pad = re.search(r"setPadding\((\d+),", row_card)
    check("[STATIC] row inset plus row-card inset is 16 dp",
          row_pad is not None and card_pad is not None
          and int(row_pad.group(1)) + int(card_pad.group(1)) == 16)
    check("[STATIC] row cards use zero horizontal content padding",
          source.count("= rowCard()") >= 4)
    check("[STATIC] row-card section titles carry the 16 dp inset",
          "setPadding(dp(16), 0, dp(16), dp(8))"
          in method(source, "rowSectionTitle"))
    check("[STATIC] row dividers are 1 dp and inset 16 dp",
          "dp(1)" in row_divider and "leftMargin = dp(16)" in row_divider)
    check("[STATIC] text links use the primary colour",
          "GOLD" in text_link and "dp(48)" in text_link)

    # ---- devices tab hierarchy -----------------------------------------
    self_card = method(source, "selfDeviceCard")
    update_self = method(source, "updateSelfCard")
    other_card = method(source, "otherDevicesCard")
    render = method(source, "renderDevices")
    drow = method(source, "deviceRow")
    detail = method(source, "openDeviceDetail")
    check("[STATIC] capability chips are gone", "chipRow" not in source)
    check("[STATIC] self card drops the model/runtime/address lines",
          all(k not in self_card for k in
              ("modelSummary", "runtimeSummary", "地址 ·"))
          and all(k not in update_self for k in
                  ("modelSummary", "runtimeSummary", "地址 ·")))
    check("[STATIC] self card uses the attention line",
          "attentionLine(Devices.runtime(this), running)" in update_self)
    check("[STATIC] devices-tab footer statusView is gone",
          "statusView" not in source)
    check("[STATIC] stale send hint is gone",
          "照片自动同步；文字/文件用上方按钮" not in source)
    check("[STATIC] other-device rows drop capabilities",
          "capsLine" not in drow and ".caps" not in drow)
    check("[STATIC] registry entries are filtered by id shape",
          "isDisplayableId" in render)
    check("[STATIC] refresh is a primary text link",
          'textLink("刷新"' in other_card)
    check("[STATIC] connection settings row has a secondary line",
          "服务器地址与 Token" in method(source, "connectionSettingsCard"))
    check("[STATIC] detail sheet adds model and version rows",
          "Devices.modelSummary()" in detail and '"版本"' in detail)
    check("[STATIC] detail sheet runtime state omits the version",
          "Devices.runtimeState(d.runtime)" in detail)
    check("[STATIC] attention line aligns with the device name",
          "selfAttentionView.setPadding(dp(33)" in self_card)

    # ---- send tab hierarchy --------------------------------------------
    send = method(source, "sendCard")
    check("[STATIC] clipboard send is the first action",
          0 <= send.find("发送当前剪贴板") < send.find("选择文件"))
    check("[STATIC] clipboard send is the only filled button",
          'button("发送当前剪贴板", true' in send
          and 'button("选择文件…", false' in send
          and 'button("选择照片…", false' in send)
    check("[STATIC] file/photo buttons keep a 12 dp gap",
          "leftMargin = dp(12)" in send)
    check("[STATIC] send-text button is outlined",
          'outlinedButton("发送文字到 Mac"' in send
          and "materialButtonOutlinedStyle" in method(source, "outlinedButton"))
    check("[STATIC] send groups live in one card titled 更多",
          'rowSectionTitle("更多")' in send_case
          and send_case.count("collapsibleGroup(") == 3)

    # ---- plugins tab: one card, collapsible bodies ---------------------
    expand = method(source, "expandableRow")
    check("[STATIC] plugin rows share the row look",
          "rowBase()" in method(source, "pluginRow"))
    check("[STATIC] group heads share the row look",
          source.count("head = rowBase()") >= 2)
    check("[STATIC] inference and remote are collapsible plugin rows",
          'expandableRow("推理服务"' in plugins_card
          and 'expandableRow("远程控制"' in plugins_card)
    check("[STATIC] collapsible plugin rows start collapsed",
          "View.GONE" in expand and ", false)" in plugins_card)
    check("[STATIC] inference row status follows the ticker",
          "inferRowStatus.setText" in source
          and "refreshInference(false)" in source)

    # ---- [HOST-PURE] normalizeTab extracted from the real source -------
    norm = method(source, "normalizeTab")
    if not norm:
        check("[HOST-PURE] normalizeTab exists in MainActivity", False)
    else:
        header = "\n".join(
            f"    static final int {name} = {value};"
            for name, value in constants.items())
        stub = (
            "public final class TabLogic {\n"
            + header + "\n"
            + "    " + norm.strip() + "\n"
            + "    private static int fail;\n"
            + "    private static void check(String n, boolean c) {\n"
            + "        System.out.println((c ? \"PASS  \" : \"FAIL  \") + n);\n"
            + "        if (!c) fail++;\n"
            + "    }\n"
            + "    public static void main(String[] a) {\n"
            + "        check(\"fresh 0 stays 0\", normalizeTab(0) == TAB_DEVICES);\n"
            + "        check(\"1 stays 1\", normalizeTab(1) == TAB_SEND);\n"
            + "        check(\"2 stays 2\", normalizeTab(2) == TAB_PLUGINS);\n"
            + "        check(\"-1 falls back to devices\", normalizeTab(-1) == TAB_DEVICES);\n"
            + "        check(\"3 falls back to devices\", normalizeTab(3) == TAB_DEVICES);\n"
            + "        check(\"99 falls back to devices\", normalizeTab(99) == TAB_DEVICES);\n"
            + "        if (fail > 0) System.exit(1);\n"
            + "    }\n"
            + "}\n")
        tmp = Path(tempfile.mkdtemp(prefix="nav-ui-test-"))
        try:
            java_file = tmp / "TabLogic.java"
            java_file.write_text(stub, encoding="utf-8")
            javac = shutil.which("javac")
            java = shutil.which("java")
            if not javac or not java:
                check("[HOST-PURE] javac/java available", False)
            else:
                build = subprocess.run(
                    [javac, "-d", str(tmp), str(java_file)],
                    capture_output=True, text=True)
                if build.returncode != 0:
                    check("[HOST-PURE] extracted normalizeTab compiles", False,
                          build.stderr.strip()[:300])
                else:
                    check("[HOST-PURE] extracted normalizeTab compiles", True)
                    run = subprocess.run(
                        [java, "-cp", str(tmp), "TabLogic"],
                        capture_output=True, text=True)
                    lines = [ln for ln in run.stdout.splitlines() if ln.strip()]
                    for line in lines:
                        if line.startswith("PASS"):
                            passed += 1
                        else:
                            failed += 1
                        print(line.replace("PASS  ", "PASS  [HOST-PURE] ")
                                  .replace("FAIL  ", "FAIL  [HOST-PURE] "))
                    if run.returncode != 0:
                        print(run.stderr.strip()[:400])
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    # ---- [HOST-PURE] navMode / twoPane ---------------------------------
    nav_constants = dict(re.findall(
        r"private static final int (NAV_[A-Z_]+)\s*=\s*(\d+);", source))
    nav_fn = method(source, "navMode")
    pane_fn = method(source, "twoPane")
    width_fn = method(source, "columnWidthPx")
    if not nav_fn or not pane_fn or not width_fn:
        check("[HOST-PURE] navMode/twoPane/columnWidthPx exist in MainActivity",
              False)
    else:
        header = "\n".join(
            f"    static final int {n} = {v};"
            for n, v in nav_constants.items())
        stub = (
            "public final class LayoutLogic {\n"
            + header + "\n"
            + "    " + nav_fn.strip() + "\n"
            + "    " + pane_fn.strip() + "\n"
            + "    " + width_fn.strip() + "\n"
            + "    private static int fail;\n"
            + "    private static void check(String n, boolean c) {\n"
            + "        System.out.println((c ? \"PASS  \" : \"FAIL  \") + n);\n"
            + "        if (!c) fail++;\n"
            + "    }\n"
            + "    public static void main(String[] a) {\n"
            + "        check(\"361x794 is bottom\", navMode(361, 794) == NAV_BOTTOM);\n"
            + "        check(\"794x361 is rail\", navMode(794, 361) == NAV_RAIL);\n"
            + "        check(\"599x900 is bottom\", navMode(599, 900) == NAV_BOTTOM);\n"
            + "        check(\"600x900 is rail\", navMode(600, 900) == NAV_RAIL);\n"
            + "        check(\"1000x500 is rail\", navMode(1000, 500) == NAV_RAIL);\n"
            + "        check(\"twoPane 719 is false\", !twoPane(719));\n"
            + "        check(\"twoPane 720 is true\", twoPane(720));\n"
            + "        check(\"columnWidthPx normal\", columnWidthPx(800, 48, 2000) == 704);\n"
            + "        check(\"columnWidthPx clamps to max\", columnWidthPx(2000, 48, 840) == 840);\n"
            + "        check(\"columnWidthPx tiny avail is 0\", columnWidthPx(90, 48, 840) == 0);\n"
            + "        check(\"columnWidthPx exact padding is 0\", columnWidthPx(96, 48, 840) == 0);\n"
            + "        if (fail > 0) System.exit(1);\n"
            + "    }\n"
            + "}\n")
        run_java("navMode/twoPane/columnWidthPx",
                 {"LayoutLogic.java": stub}, "LayoutLogic")

    # ---- [HOST-PURE] Devices id filter and attention line --------------
    devices_src = (ROOT / "src/ai/onezion/phoneclip/Devices.java").read_text(
        encoding="utf-8")
    attention = method(devices_src, "attentionLine")
    displayable = method(devices_src, "isDisplayableId")
    if not attention or not displayable:
        check("[HOST-PURE] Devices.attentionLine and isDisplayableId exist",
              False)
    else:
        shim = (
            "package org.json;\n"
            "import java.util.HashMap;\n"
            "import java.util.Map;\n"
            "public class JSONObject {\n"
            "    private final Map<String, Object> map = new HashMap<>();\n"
            "    public JSONObject() {}\n"
            "    public JSONObject put(String key, Object value) {\n"
            "        map.put(key, value);\n"
            "        return this;\n"
            "    }\n"
            "    public JSONObject optJSONObject(String key) {\n"
            "        Object v = map.get(key);\n"
            "        return v instanceof JSONObject ? (JSONObject) v : null;\n"
            "    }\n"
            "    public boolean optBoolean(String key, boolean fallback) {\n"
            "        Object v = map.get(key);\n"
            "        return v instanceof Boolean ? ((Boolean) v).booleanValue() : fallback;\n"
            "    }\n"
            "}\n")
        stub = (
            "import org.json.JSONObject;\n"
            "public final class DevicesLogic {\n"
            + "    " + attention.strip() + "\n"
            + "    " + displayable.strip() + "\n"
            + "    static JSONObject rt(Boolean ignoring, Boolean on, Boolean downloaded) {\n"
            + "        JSONObject o = new JSONObject();\n"
            + "        if (ignoring != null) o.put(\"battery\", new JSONObject().put(\"ignoring\", ignoring));\n"
            + "        if (on != null) {\n"
            + "            JSONObject inf = new JSONObject().put(\"on\", on);\n"
            + "            if (downloaded != null) inf.put(\"downloaded\", downloaded);\n"
            + "            o.put(\"inference\", inf);\n"
            + "        }\n"
            + "        return o;\n"
            + "    }\n"
            + "    private static int fail;\n"
            + "    private static void check(String n, boolean c) {\n"
            + "        System.out.println((c ? \"PASS  \" : \"FAIL  \") + n);\n"
            + "        if (!c) fail++;\n"
            + "    }\n"
            + "    public static void main(String[] a) {\n"
            + "        check(\"phone id\", isDisplayableId(\"phone-0a1b2c3d\"));\n"
            + "        check(\"mac id\", isDisplayableId(\"mac-12ab34cd\"));\n"
            + "        check(\"probe hidden\", !isDisplayableId(\"probe-00000000\"));\n"
            + "        check(\"bad hex hidden\", !isDisplayableId(\"phone-XYZ\"));\n"
            + "        check(\"empty hidden\", !isDisplayableId(\"\"));\n"
            + "        check(\"null hidden\", !isDisplayableId(null));\n"
            + "        check(\"null runtime, running\", attentionLine(null, true).equals(\"\"));\n"
            + "        check(\"not running\", attentionLine(null, false).equals(\"服务未启动\"));\n"
            + "        check(\"background restricted\", attentionLine(rt(false, null, null), true).equals(\"后台受限，可能断连\"));\n"
            + "        check(\"background fine\", attentionLine(rt(true, null, null), true).equals(\"\"));\n"
            + "        check(\"inference not downloaded\", attentionLine(rt(null, true, false), true).equals(\"推理模型未下载\"));\n"
            + "        check(\"inference downloaded\", attentionLine(rt(null, true, true), true).equals(\"\"));\n"
            + "        check(\"inference off\", attentionLine(rt(null, false, false), true).equals(\"\"));\n"
            + "        check(\"missing downloaded flag\", attentionLine(rt(null, true, null), true).equals(\"\"));\n"
            + "        check(\"missing ignoring flag\", attentionLine(new JSONObject().put(\"battery\", new JSONObject()), true).equals(\"\"));\n"
            + "        check(\"empty runtime\", attentionLine(new JSONObject(), true).equals(\"\"));\n"
            + "        check(\"conditions join in order\", attentionLine(rt(false, true, false), false).equals(\"服务未启动 · 后台受限，可能断连 · 推理模型未下载\"));\n"
            + "        check(\"restricted only\", attentionLine(rt(false, true, true), true).equals(\"后台受限，可能断连\"));\n"
            + "        check(\"inference only\", attentionLine(rt(true, true, false), true).equals(\"推理模型未下载\"));\n"
            + "        if (fail > 0) System.exit(1);\n"
            + "    }\n"
            + "}\n")
        run_java("Devices.attentionLine/isDisplayableId",
                 {"org/json/JSONObject.java": shim,
                  "DevicesLogic.java": stub},
                 "DevicesLogic")

    print(f"\nnav_ui_test: {passed} passed, {failed} failed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
