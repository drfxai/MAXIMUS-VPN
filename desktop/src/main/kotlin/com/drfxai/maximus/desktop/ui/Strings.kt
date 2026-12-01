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
    NAV_FINDER("Config finder", "یابندهٔ کانفیگ"),
    NAV_ROUTING("Routing", "مسیریابی"),
    FINDER_SUBTITLE("Public configs from subscription lists and Telegram channels, each tested inside a real tunnel", "کانفیگ‌های عمومی از فهرست‌های اشتراک و کانال‌های تلگرام، هرکدام داخل یک تونل واقعی آزمایش می‌شود"),
    FINDER_START("Search and test", "جست‌وجو و آزمایش"),
    FINDER_STOP("Stop (keep results)", "توقف (نتایج حفظ می‌شود)"),
    FINDER_RETEST("Re-test", "آزمایش دوباره"),
    FINDER_SOURCES("Sources", "منابع"),
    FINDER_SOURCES_HINT("One per line: tg:<channel> or an https subscription URL. Empty = the bundled 400 public channels (via the Google mirror).", "هر خط یکی: tg:<کانال> یا نشانی https اشتراک. خالی = ۴۰۰ کانال عمومی همراه برنامه (از طریق میرور گوگل)."),
    FINDER_RESULTS("Working configs", "کانفیگ‌های کارا"),
    FINDER_NONE("Nothing yet. Start a search; results appear as each test finishes.", "هنوز چیزی نیست. جست‌وجو را شروع کنید؛ نتایج با پایان هر آزمایش نمایش داده می‌شود."),
    FINDER_ADD("Add to my configs", "افزودن به کانفیگ‌های من"),
    FINDER_UNTRUSTED("Public configs are run by strangers: use them for browsing, not for anything private.", "کانفیگ‌های عمومی را دیگران اداره می‌کنند: برای وب‌گردی مناسب‌اند، نه کارهای خصوصی."),
    ALL_COUNTRIES("All", "همه"),
    SORT_LATENCY("Fastest", "سریع‌ترین"),
    SORT_COUNTRY("Country", "کشور"),
    MAX_LATENCY("Max latency", "حداکثر تأخیر"),
    CLEAN_IP_TITLE("Clean Cloudflare IPs", "آی‌پی‌های تمیز کلادفلر"),
    CLEAN_IP_HINT("Random addresses from Cloudflare's ranges, ranked by TLS handshake time from this network.", "آدرس‌های تصادفی از محدوده‌های کلادفلر، مرتب‌شده بر اساس زمان دست‌دهی TLS از همین شبکه."),
    CLEAN_IP_SCAN("Scan", "اسکن"),
    CLEAN_IP_USE("Use for Shir o Khorshid CDN edge", "استفاده برای لبهٔ CDN شیر و خورشید"),
    ROUTING_SUBTITLE("What goes through the tunnel, what goes direct, what is blocked", "چه چیزی از تونل برود، چه چیزی مستقیم و چه چیزی مسدود شود"),
    IRAN_DIRECT("Iranian sites and IPs go direct", "سایت‌ها و آی‌پی‌های ایرانی مستقیم"),
    IRAN_DIRECT_HINT(".ir domains, Iranian sites (geosite) and Iranian IPs (geoip) skip the tunnel.", "دامنه‌های .ir، سایت‌های ایرانی (geosite) و آی‌پی‌های ایران (geoip) از تونل عبور نمی‌کنند."),
    PING_DIRECT("Ping (ICMP) stays direct", "پینگ (ICMP) مستقیم بماند"),
    RULES_DIRECT("Direct", "مستقیم"),
    RULES_PROXY("Through the tunnel", "از طریق تونل"),
    RULES_BLOCK("Block", "مسدود"),
    RULES_HINT("Domains (example.com = it and its subdomains, full:a.example.com, keyword:word) or IPs/CIDRs, one per line.", "دامنه‌ها (example.com یعنی خودش و زیردامنه‌ها، full:a.example.com، keyword:واژه) یا آی‌پی/CIDR، هر خط یکی."),
    APP_BYPASS("App Bypass", "عبور برنامه‌ها"),
    APP_BYPASS_HINT("These programs (e.g. game.exe) skip the tunnel. TUN mode only.", "این برنامه‌ها (مثلاً game.exe) از تونل عبور نمی‌کنند. فقط در حالت TUN."),
    SAVE_RULES("Save rules", "ذخیرهٔ قوانین"),
    RULES_INVALID("Not understood: %s", "نامفهوم: %s"),
    MODE_GROUP("Connection mode", "حالت اتصال"),
    MODE_TUN("TUN (all apps)", "TUN (همهٔ برنامه‌ها)"),
    MODE_TUN_HINT("A virtual network adapter carries every app's traffic and DNS. Needs administrator rights once.", "یک آداپتور شبکهٔ مجازی ترافیک و DNS همهٔ برنامه‌ها را می‌برد. یک‌بار دسترسی مدیر لازم است."),
    MODE_PROXY("Windows System Proxy", "پراکسی سیستم ویندوز"),
    MODE_PROXY_HINT("No administrator rights. Browsers and apps that use the system proxy go through; your earlier proxy settings come back after Disconnect, Exit or a crash.", "بدون دسترسی مدیر. مرورگرها و برنامه‌هایی که از پراکسی سیستم استفاده می‌کنند عبور می‌کنند؛ تنظیمات قبلی پس از قطع، خروج یا کرش برمی‌گردد."),
    PREFLIGHT("Check real pages before Connected", "بررسی صفحه‌های واقعی پیش از «متصل»"),
    PREFLIGHT_HINT("YouTube and gstatic must load through the tunnel before the app says Connected.", "پیش از نمایش «متصل»، یوتیوب و gstatic باید از تونل باز شوند."),
    QUALITY_SMART("Smart Connect tests my configs by real speed", "اتصال هوشمند کانفیگ‌هایم را با سرعت واقعی می‌سنجد"),
    QUALITY_SMART_HINT("Tests in parallel: page load and throughput, not just ping.", "آزمایش هم‌زمان: بارگذاری صفحه و سرعت انتقال، نه فقط پینگ."),
    ENGINE_OPTIONS("Psiphon and Shir o Khorshid", "سایفون و شیر و خورشید"),
    PSIPHON_COUNTRY("Exit country", "کشور خروجی"),
    PSIPHON_COUNTRY_ANY("Any", "هر کشوری"),
    CDN_EDGE("CDN edge IPs (Shir o Khorshid)", "آی‌پی‌های لبهٔ CDN (شیر و خورشید)"),
    CDN_EDGE_HINT("Optional IPv4 addresses or CIDRs, space separated. Use the Clean IP finder to fill it.", "اختیاری: آدرس‌های IPv4 یا CIDR با فاصله. با یابندهٔ آی‌پی تمیز پر کنید."),
    CDN_SNI("SNI names (optional)", "نام‌های SNI (اختیاری)"),
    GATEWAY_GROUP("Mobile / LAN Gateway", "دروازهٔ موبایل / شبکهٔ محلی"),
    GATEWAY("Share this connection with my LAN", "اشتراک این اتصال با شبکهٔ محلی"),
    GATEWAY_HINT("Phones and PCs on the same Wi-Fi can use this PC as a SOCKS5/HTTP proxy. Off by default.", "گوشی‌ها و رایانه‌های همان وای‌فای می‌توانند از این رایانه به‌عنوان پراکسی SOCKS5/HTTP استفاده کنند. پیش‌فرض خاموش."),
    GATEWAY_PORT("Port", "پورت"),
    GATEWAY_ADDRESS("On your phone, set the Wi-Fi proxy to", "روی گوشی، پراکسی وای‌فای را این قرار دهید"),
    UPDATES("Updates", "به‌روزرسانی"),
    CHECK_UPDATES("Check for updates", "بررسی به‌روزرسانی"),
    AUTO_UPDATES("Check GitHub Releases at start", "بررسی GitHub Releases هنگام شروع"),
    UPDATE_AVAILABLE("Update available: %s", "به‌روزرسانی موجود: %s"),
    UPDATE_INSTALL("Download, verify and install", "دانلود، تأیید و نصب"),
    UPDATE_NONE("This is the latest version.", "این آخرین نسخه است."),
    UPDATE_VERIFY_NOTE("Installed only if the size and SHA-256 match the release's SHA256SUMS-windows.txt.", "فقط اگر اندازه و SHA-256 با SHA256SUMS-windows.txt انتشار یکی باشد نصب می‌شود."),
    WIZARD_TITLE("Quick start", "شروع سریع"),
    WIZARD_RUNNING("Checking this network…", "در حال بررسی این شبکه…"),
    WIZARD_INTRO("A few direct checks of this network pick a good starting method.", "چند بررسی مستقیم این شبکه، روش شروع مناسبی انتخاب می‌کند."),
    WIZARD_APPLY("Use this", "استفاده"),
    WIZARD_SKIP("Skip", "رد کردن"),
    WIZARD_RERUN("Run the quick-start check again", "اجرای دوبارهٔ بررسی شروع سریع"),
    PUBLIC_IP("Public IP", "آی‌پی عمومی"),
    DURATION("Connected for", "مدت اتصال"),
    UPLOAD("Up", "ارسال"),
    DOWNLOAD("Down", "دریافت"),
    LOG_ALL("All", "همه"),
    LOG_LIVE("Live", "زنده"),
    LOG_EXPORT_FILE("Export log file", "ذخیره فایل گزارش"),
    LOG_SHARE_FILE("Send log file", "ارسال فایل گزارش"),
    LOG_SAVED("Log file saved (secrets and personal data removed)", "فایل گزارش ذخیره شد (اطلاعات محرمانه و شخصی حذف شد)"),
    LOG_SHARE_READY("Log file copied: paste it into Telegram, e-mail or any chat. Its folder is open.", "فایل گزارش کپی شد: آن را در تلگرام، ایمیل یا هر گفتگویی جای‌گذاری کنید. پوشه‌اش باز شد."),
    LOG_EXPORT_FAILED("Could not write the log file", "نوشتن فایل گزارش ممکن نشد"),
    LOG_DNS_HINT("Checks that names resolve through the tunnel to public IPv4 addresses only (no IPv6, no filtered answers).", "بررسی می‌کند نام‌ها از راه تونل فقط به آدرس‌های عمومی IPv4 برسند (بدون IPv6 و بدون پاسخ فیلترشده)."),
    LOG_FILTER_ERRORS("Errors & Reports", "خطاها و گزارش‌ها"),
    LOG_FILTER_VPN("VPN & Core", "VPN و هسته"),
    LOG_FILTER_SERVER("Server & Net", "سرور و شبکه"),
    LOG_FILTER_UI("UI & App", "رابط و برنامه"),
    LOG_HELPER("Helper", "سرویس"),
    LOG_ACTIVE("ACTIVE", "فعال"),
    LOG_IDLE("IDLE", "غیرفعال"),
    LOG_STANDBY("STANDBY", "آماده"),
    LOG_NONE("None", "ندارد"),
    LOG_DISCONNECTED("Disconnected", "قطع"),
    LOG_REDACTED("REDACTED", "پنهان‌شده"),
    SHIROKHORSHID("Shir o Khorshid", "شیر و خورشید"),
    SHIROKHORSHID_DESC("Community Psiphon fork for Iran: CDN-fronted scan, optional CDN edge IPs", "نسخهٔ جامعه‌محور سایفون برای ایران: اسکن پشت CDN، آی‌پی لبهٔ CDN اختیاری"),
    CHAINS("Chains", "زنجیره‌ها"),
    CHAINS_HINT("Two hops: the second sees the first one's exit, not you", "دو مرحله: مرحلهٔ دوم خروجی مرحلهٔ اول را می‌بیند، نه شما"),
    CHAIN_PSIPHON_NODE("Psiphon → %s", "سایفون ← %s"),
    CHAIN_NODE_PSIPHON("%s → Psiphon", "%s ← سایفون"),
    CHAIN_LANTERN_NODE("Lantern → %s", "لنترن ← %s"),
    CHAIN_NEEDS_NODE("Add a personal config to build a chain.", "برای ساخت زنجیره یک کانفیگ شخصی اضافه کنید."),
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
        FailureCode.PREFLIGHT_FAILED -> if (fa) "تونل بالا آمد اما صفحه‌های واقعی (یوتیوب) از آن باز نشدند." else "The tunnel came up, but real pages (YouTube) did not load through it."
        FailureCode.CANCELLED -> if (fa) "لغو شد." else "Cancelled."
        FailureCode.UNKNOWN -> if (fa) "خطای ناشناخته." else "Unknown error."
    }
}
