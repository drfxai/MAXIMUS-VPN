package com.drfxai.maximus.desktop.ui

import com.drfxai.maximus.core.failure.FailureCode
import com.drfxai.maximus.core.ipc.TunnelState

/** UI text in English and Persian. Every key carries both, so a missing translation cannot compile. */
enum class S(val en: String, val fa: String) {
    APP_NAME("MAXIMUS VPN", "ماکسیموس VPN"),
    BUILD_BADGE("Windows x64", "ویندوز x64"),
    NAV_HOME("Home", "خانه"),
    NAV_ENGINES("Connection", "اتصال"),
    NAV_NODES("Personal configs", "کانفیگ‌های شخصی"),
    NAV_LOGS("Logs", "گزارش‌ها"),
    NAV_SETTINGS("Settings", "تنظیمات"),
    CONNECT("Connect", "اتصال"),
    DISCONNECT("Disconnect", "قطع اتصال"),
    CANCEL("Cancel", "لغو"),
    VERIFY("Verify traffic", "بررسی ترافیک"),
    STATUS("Status", "وضعیت"),
    EXIT_IP("Exit IP", "آی‌پی خروجی"),
    COUNTRY("Country", "کشور"),
    VIA("Through", "از طریق"),
    ATTEMPTS("Attempts", "تلاش‌ها"),
    CONNECTED_FOR("Connected for", "مدت اتصال"),
    ENGINE("Connection method", "روش اتصال"),
    SMART("Smart Connect", "اتصال هوشمند"),
    SMART_HINT("Tries the best method for this network and falls back automatically.", "بهترین روش را برای این شبکه امتحان می‌کند و در صورت شکست، خودکار روش بعدی را می‌آزماید."),
    LANTERN("Lantern / Radiance", "لنترن / رادیانس"),
    PSIPHON_OVER_LANTERN("Psiphon over Lantern", "سایفون روی لنترن"),
    PSIPHON("Psiphon", "سایفون"),
    MANUAL_HINT("A manual pick runs exactly that method and never switches.", "انتخاب دستی فقط همان روش را اجرا می‌کند و تغییر نمی‌کند."),
    PERSONAL_CONFIGS("Personal configs", "کانفیگ‌های شخصی"),
    NO_NODES("No personal configs yet. Add one in Personal configs.", "هنوز کانفیگ شخصی ندارید. از بخش کانفیگ‌های شخصی اضافه کنید."),
    ADD_HINT("Paste share links (vless, vmess, trojan, ss, hysteria2, tuic, wireguard), sing-box JSON, or a subscription URL.",
        "لینک‌ها (vless، vmess، trojan، ss، hysteria2، tuic، wireguard)، JSON سینگ‌باکس یا آدرس اشتراک را اینجا بچسبانید."),
    IMPORT("Import", "وارد کردن"),
    IMPORT_FILE("Import file…", "وارد کردن از فایل…"),
    IMPORTED("Imported %d, skipped %d", "%d مورد وارد شد، %d مورد رد شد"),
    SUBSCRIPTIONS("Subscriptions", "اشتراک‌ها"),
    REFRESH("Refresh", "به‌روزرسانی"),
    REFRESH_ALL("Refresh all", "به‌روزرسانی همه"),
    TEST("Test", "تست"),
    TEST_ALL("Test all", "تست همه"),
    EDIT("Edit", "ویرایش"),
    DELETE("Delete", "حذف"),
    SAVE("Save", "ذخیره"),
    NAME("Name", "نام"),
    OUTBOUND_JSON("sing-box outbound JSON", "JSON خروجی سینگ‌باکس"),
    INVALID_JSON("This is not a valid sing-box outbound.", "این یک خروجی معتبر سینگ‌باکس نیست."),
    UNTESTED("not tested", "تست نشده"),
    TEST_FAILED("failed", "ناموفق"),
    TESTING("testing…", "در حال تست…"),
    CONNECT_THIS("Connect", "اتصال"),
    LOGS_TITLE("Helper and engine logs (secrets removed)", "گزارش سرویس و موتورها (بدون اطلاعات محرمانه)"),
    COPY("Copy", "کپی"),
    DIAGNOSTICS("Run diagnostics", "اجرای عیب‌یابی"),
    LANGUAGE("Language", "زبان"),
    AUTOSTART("Start MAXIMUS VPN when I sign in to Windows", "اجرای ماکسیموس VPN هنگام ورود به ویندوز"),
    HELPER_TASK("Start the helper at sign-in without a UAC prompt (installed app only)", "اجرای سرویس هنگام ورود بدون پرسش UAC (فقط نسخهٔ نصبی)"),
    KILL_SWITCH("Kill switch", "کلید قطع اضطراری"),
    NODES_IN_SMART("Let Smart Connect use my personal configs", "اتصال هوشمند از کانفیگ‌های شخصی من هم استفاده کند"),
    VERSION("Version", "نسخه"),
    UNSIGNED_NOTE("Not code-signed yet: Windows SmartScreen may warn (More info → Run anyway).", "هنوز امضای دیجیتال ندارد و ممکن است SmartScreen هشدار دهد (More info → Run anyway)."),
    HELPER_NEEDED("Connecting needs administrator rights once (Windows will ask).", "برای اتصال یک‌بار دسترسی مدیر لازم است (ویندوز می‌پرسد)."),
    ERROR("Error", "خطا"),
    CF_STATE("Direct Cloudflare reachability", "دسترسی مستقیم به کلادفلر"),
    YOU("You", "شما"),
    EXIT("Exit", "خروجی"),
    SMART_HINT_SHORT("Picks the best working method for this network", "بهترین روش کارا برای این شبکه را انتخاب می‌کند"),
    MANUAL_HINT_SHORT("Runs only this method", "فقط همین روش اجرا می‌شود"),
    VERIFIED("Verified", "تأییدشده"),
    STATUS_OFF("Off", "خاموش"),
    STATUS_FAILED("Failed", "ناموفق"),
    CHANGE_METHOD("click to change", "برای تغییر کلیک کنید"),
    ROUTE_LINE("This PC → MAXIMUS tunnel (wintun) → Internet", "این رایانه ← تونل ماکسیموس VPN (wintun) ← اینترنت"),
    RECOMMENDED("Recommended", "پیشنهادی"),
    NODES_SUBTITLE("Your own servers: share links, sing-box JSON or subscriptions", "سرورهای خودتان: لینک، JSON سینگ‌باکس یا اشتراک"),
    UP_TO_DATE("up to date", "به‌روز"),
    NO_NODES_HERE("No personal configs yet. Paste a link above to add one.", "هنوز کانفیگ شخصی ندارید. یک لینک را بالا بچسبانید."),
    CONNECTION_GROUP("Connection", "اتصال"),
    KILL_SWITCH_HINT("Nothing leaves this PC outside the tunnel until you disconnect.", "تا قطع دستی، هیچ ترافیکی خارج از تونل از این رایانه خارج نمی‌شود."),
    WINDOWS_GROUP("Windows", "ویندوز"),
    ABOUT("About", "درباره"),
    ;

    fun t(lang: String): String = if (lang == "fa") fa else en
}

fun stateText(state: TunnelState, lang: String): String = when (state) {
    TunnelState.IDLE -> if (lang == "fa") "قطع" else "Disconnected"
    TunnelState.CONNECTING -> if (lang == "fa") "در حال اتصال…" else "Connecting…"
    TunnelState.CONNECTED -> if (lang == "fa") "متصل" else "Connected"
    TunnelState.KILL_SWITCH -> if (lang == "fa") "قطع اضطراری فعال: ترافیک مسدود است" else "Kill switch on: traffic blocked"
    TunnelState.FAILED -> if (lang == "fa") "اتصال ناموفق" else "Connection failed"
    TunnelState.DISCONNECTING -> if (lang == "fa") "در حال قطع…" else "Disconnecting…"
}

fun failureText(code: FailureCode, lang: String): String {
    val fa = lang == "fa"
    return when (code) {
        FailureCode.ENGINE_MISSING -> if (fa) "فایل موتور در این نسخه وجود ندارد." else "An engine file is missing from this build."
        FailureCode.ENGINE_CRASHED -> if (fa) "موتور به‌طور غیرمنتظره بسته شد." else "The engine stopped unexpectedly."
        FailureCode.ENGINE_TIMEOUT -> if (fa) "موتور در زمان مقرر آماده نشد." else "The engine was not ready in time."
        FailureCode.LANTERN_NO_ROUTE -> if (fa) "لنترن مسیری پیدا نکرد." else "Lantern could not find a route."
        FailureCode.PSIPHON_NO_TUNNEL -> if (fa) "سایفون در زمان مقرر تونلی نساخت. «سایفون روی لنترن» را امتحان کنید." else "Psiphon built no tunnel in time. Try Psiphon over Lantern."
        FailureCode.PORT_IN_USE -> if (fa) "پورت محلی در حال استفاده است." else "A local port is already in use."
        FailureCode.TUN_ACCESS_DENIED -> if (fa) "ساخت آداپتور شبکه اجازه نگرفت (دسترسی مدیر لازم است)." else "Creating the network adapter was denied (administrator rights needed)."
        FailureCode.WINTUN_MISSING -> if (fa) "فایل wintun.dll پیدا نشد." else "wintun.dll was not found."
        FailureCode.TUN_FAILED -> if (fa) "آداپتور شبکهٔ تونل راه‌اندازی نشد." else "The tunnel network adapter did not start."
        FailureCode.NO_TRAFFIC -> if (fa) "اتصال برقرار شد اما ترافیک واقعی عبور نکرد." else "Connected, but no real traffic passed."
        FailureCode.NODE_INVALID -> if (fa) "این کانفیگ معتبر نیست." else "This config is not valid."
        FailureCode.NODE_UNREACHABLE -> if (fa) "سرور این کانفیگ در دسترس نیست." else "This config's server is unreachable."
        FailureCode.TLS_FAILED -> if (fa) "دست‌دهی TLS ناموفق بود." else "The TLS handshake failed."
        FailureCode.DNS_FAILED -> if (fa) "نام دامنه پیدا نشد." else "A name could not be resolved."
        FailureCode.HELPER_UNAVAILABLE -> if (fa) "سرویس دارای دسترسی مدیر در دسترس نیست." else "The administrator helper is not available."
        FailureCode.CANCELLED -> if (fa) "لغو شد." else "Cancelled."
        FailureCode.UNKNOWN -> if (fa) "خطای ناشناخته." else "Unknown error."
    }
}
