#!/usr/bin/env python3
"""Writes Maximus Manager's strings (en, fa, ru) to app/src/main/res/values*/strings_manager.xml.

Run from the repository root after editing STRINGS. The XML files are the source the app uses;
this table only keeps the three languages side by side.
"""
from __future__ import annotations

import os
import sys

STRINGS: list[tuple[str, str, str, str]] = [
    # key, English, Persian, Russian
    ("mm_title", "Maximus Manager", "مدیر ماکسیموس", "Maximus Manager"),
    ("mm_entry_subtitle", "Your own Ubuntu servers and Cloudflare: install panels, DNS and configs from the phone",
     "سرورهای اوبونتوی خودتان و کلودفلر: نصب پنل، DNS و کانفیگ از گوشی",
     "Ваши серверы Ubuntu и Cloudflare: панели, DNS и конфиги прямо с телефона"),
    ("mm_home_subtitle", "Manage your servers over SSH", "مدیریت سرورها با SSH", "Управление серверами по SSH"),
    ("mm_back", "Back", "بازگشت", "Назад"),
    ("mm_ok", "OK", "باشه", "OK"),
    ("mm_cancel", "Cancel", "انصراف", "Отмена"),
    ("mm_continue", "Continue", "ادامه", "Продолжить"),
    ("mm_copy", "Copy", "کپی", "Копировать"),
    ("mm_clear", "Clear", "پاک کردن", "Очистить"),
    ("mm_refresh", "Refresh", "به‌روزرسانی", "Обновить"),
    ("mm_none", "None", "هیچ", "Нет"),
    ("mm_on", "On", "روشن", "Вкл."),
    ("mm_off", "Off", "خاموش", "Выкл."),
    ("mm_remove", "Remove", "حذف", "Удалить"),
    ("mm_send", "Send", "ارسال", "Отправить"),
    ("mm_stop", "Stop", "توقف", "Стоп"),
    ("mm_my_servers", "My servers", "سرورهای من", "Мои серверы"),
    ("mm_no_servers_title", "No servers yet", "هنوز سروری اضافه نشده", "Серверов пока нет"),
    ("mm_no_servers_body", "Add an Ubuntu VPS (20.04, 22.04 or 24.04) with its SSH login. The phone signs in directly; nothing goes through a third party.",
     "یک سرور مجازی اوبونتو (۲۰.۰۴، ۲۲.۰۴ یا ۲۴.۰۴) را با اطلاعات ورود SSH اضافه کنید. گوشی مستقیم وارد سرور می‌شود و هیچ واسطه‌ای در کار نیست.",
     "Добавьте VPS на Ubuntu (20.04, 22.04 или 24.04) с данными входа SSH. Телефон подключается напрямую, без посредников."),
    ("mm_installs_count", "%1$d installed", "%1$d نصب‌شده", "Установлено: %1$d"),
    ("mm_add_server", "Add server", "افزودن سرور", "Добавить сервер"),
    ("mm_edit_server", "Edit server", "ویرایش سرور", "Изменить сервер"),
    ("mm_security_note", "Passwords, keys and panel logins are kept only on this phone, encrypted with the Android Keystore. They never appear in logs or diagnostics.",
     "رمزها، کلیدها و اطلاعات ورود پنل‌ها فقط روی همین گوشی و رمزنگاری‌شده با Android Keystore نگه داشته می‌شوند و هرگز در لاگ یا گزارش عیب‌یابی نمی‌آیند.",
     "Пароли, ключи и логины панелей хранятся только на этом телефоне, зашифрованные Android Keystore, и никогда не попадают в журналы и диагностику."),
    ("mm_field_name", "Name", "نام", "Название"),
    ("mm_field_host", "IP address or host name", "آدرس IP یا نام میزبان", "IP-адрес или имя хоста"),
    ("mm_field_port", "Port", "پورت", "Порт"),
    ("mm_field_user", "User", "کاربر", "Пользователь"),
    ("mm_auth_password", "Password", "رمز عبور", "Пароль"),
    ("mm_auth_key", "SSH key", "کلید SSH", "SSH-ключ"),
    ("mm_field_password", "SSH password", "رمز SSH", "Пароль SSH"),
    ("mm_field_private_key", "Private key (paste, or generate one)", "کلید خصوصی (جای‌گذاری یا ساختن)", "Закрытый ключ (вставьте или создайте)"),
    ("mm_private_key_hidden", "Private key saved (hidden)", "کلید خصوصی ذخیره شد (پنهان)", "Закрытый ключ сохранён (скрыт)"),
    ("mm_clear_key", "Use another key", "استفاده از کلید دیگر", "Другой ключ"),
    ("mm_generate_ed25519", "New Ed25519 key", "کلید جدید Ed25519", "Новый ключ Ed25519"),
    ("mm_generate_ecdsa", "New ECDSA key", "کلید جدید ECDSA", "Новый ключ ECDSA"),
    ("mm_key_invalid", "That is not a usable private key (encrypted keys are not supported).",
     "این کلید خصوصی قابل استفاده نیست (کلیدهای رمزدار پشتیبانی نمی‌شوند).",
     "Этот закрытый ключ не подходит (ключи с паролем не поддерживаются)."),
    ("mm_public_key", "Public key", "کلید عمومی", "Открытый ключ"),
    ("mm_public_key_hint", "Add this line to ~/.ssh/authorized_keys on the server before saving. Or add the server with its password first and use Key login on its page.",
     "پیش از ذخیره، این خط را به ‎~/.ssh/authorized_keys‎ روی سرور اضافه کنید. یا سرور را اول با رمز اضافه کنید و در صفحه‌اش «ورود با کلید» را بزنید.",
     "Перед сохранением добавьте эту строку в ~/.ssh/authorized_keys на сервере. Или добавьте сервер с паролем и нажмите «Вход по ключу» на его странице."),
    ("mm_check_and_save", "Check and save", "بررسی و ذخیره", "Проверить и сохранить"),
    ("mm_tofu_note", "The phone shows the server's SSH fingerprint for you to trust once. If it ever changes, Maximus stops before sending your password.",
     "گوشی اثر انگشت SSH سرور را یک بار برای تأیید نشان می‌دهد. اگر روزی تغییر کند، ماکسیموس پیش از فرستادن رمز شما متوقف می‌شود.",
     "Телефон один раз покажет отпечаток SSH-ключа сервера для подтверждения. Если он изменится, Maximus остановится до отправки пароля."),
    ("mm_remove_server", "Remove server", "حذف سرور", "Удалить сервер"),
    ("mm_remove_server_body", "Remove %1$s and its saved logins from this phone? Nothing on the server changes.",
     "%1$s و اطلاعات ورود ذخیره‌شده‌اش از این گوشی حذف شود؟ روی سرور چیزی تغییر نمی‌کند.",
     "Удалить %1$s и сохранённые логины с телефона? На сервере ничего не изменится."),
    ("mm_trust_title", "Trust this server?", "به این سرور اعتماد می‌کنید؟", "Доверять этому серверу?"),
    ("mm_trust_body", "%1$s port %2$d shows this SSH key fingerprint:", "‏%1$s روی پورت %2$d این اثر انگشت کلید SSH را نشان می‌دهد:",
     "%1$s, порт %2$d, показывает отпечаток SSH-ключа:"),
    ("mm_trust_hint", "If you can, compare it with: ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub on the server.",
     "در صورت امکان آن را با خروجی ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub روی سرور مقایسه کنید.",
     "По возможности сравните с выводом ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub на сервере."),
    ("mm_trust_connect", "Trust and sign in", "اعتماد و ورود", "Доверять и войти"),
    ("mm_key_changed_title", "Server key changed", "کلید سرور تغییر کرده", "Ключ сервера изменился"),
    ("mm_key_changed_body", "The server now shows a different SSH key. Nothing was sent. This happens after a reinstall, but it can also mean someone is in the middle of the connection.",
     "سرور اکنون کلید SSH دیگری نشان می‌دهد. چیزی ارسال نشد. این بعد از نصب دوباره پیش می‌آید، اما ممکن است نشانهٔ شنود در مسیر هم باشد.",
     "Сервер показывает другой SSH-ключ. Ничего не отправлено. Так бывает после переустановки, но это может означать и перехват соединения."),
    ("mm_key_was", "Trusted: %1$s", "مورد اعتماد: %1$s", "Доверенный: %1$s"),
    ("mm_key_now", "Now: %1$s", "اکنون: %1$s", "Сейчас: %1$s"),
    ("mm_key_changed_confirm", "I rebuilt this server and checked the new key", "این سرور را از نو ساخته‌ام و کلید جدید را بررسی کرده‌ام",
     "Я переустановил сервер и проверил новый ключ"),
    ("mm_trust_new_key", "Trust new key", "اعتماد به کلید جدید", "Доверять новому ключу"),
    ("mm_keep_blocked", "Keep blocked", "مسدود بماند", "Оставить заблокированным"),
    ("mm_loading_server", "Reading the server…", "در حال خواندن اطلاعات سرور…", "Читаю данные сервера…"),
    ("mm_system", "System", "سیستم", "Система"),
    ("mm_os", "OS", "سیستم‌عامل", "ОС"),
    ("mm_os_unsupported", "Installers are written for Ubuntu 20.04, 22.04 and 24.04.", "نصب‌کننده‌ها برای اوبونتو ۲۰.۰۴، ۲۲.۰۴ و ۲۴.۰۴ نوشته شده‌اند.",
     "Установщики рассчитаны на Ubuntu 20.04, 22.04 и 24.04."),
    ("mm_kernel", "Kernel", "کرنل", "Ядро"),
    ("mm_uptime", "Uptime", "زمان روشن بودن", "Время работы"),
    ("mm_load", "Load", "بار", "Нагрузка"),
    ("mm_access", "Access", "دسترسی", "Доступ"),
    ("mm_access_root", "root", "root", "root"),
    ("mm_access_sudo", "sudo", "sudo", "sudo"),
    ("mm_access_none", "no admin rights (installers need root or sudo)", "بدون دسترسی مدیر (نصب‌ها root یا sudo می‌خواهند)",
     "без прав администратора (нужен root или sudo)"),
    ("mm_reboot_required", "A reboot is needed to finish updates.", "برای تکمیل به‌روزرسانی‌ها راه‌اندازی دوباره لازم است.",
     "Для завершения обновлений нужна перезагрузка."),
    ("mm_upgrades_available", "%1$d package updates (%2$d security)", "%1$d به‌روزرسانی بسته (%2$d امنیتی)", "Обновлений пакетов: %1$d (безопасность: %2$d)"),
    ("mm_usage", "Usage", "مصرف", "Нагрузка"),
    ("mm_cpu", "CPU", "پردازنده", "ЦП"),
    ("mm_ram", "RAM", "رم", "ОЗУ"),
    ("mm_disk", "Disk", "دیسک", "Диск"),
    ("mm_cores", "%1$d cores", "%1$d هسته", "Ядер: %1$d"),
    ("mm_firewall", "Firewall (ufw)", "فایروال (ufw)", "Файрвол (ufw)"),
    ("mm_ufw_missing", "not installed", "نصب نیست", "не установлен"),
    ("mm_ufw_enable", "Turn on firewall", "روشن کردن فایروال", "Включить файрвол"),
    ("mm_ufw_disable", "Turn off firewall", "خاموش کردن فایروال", "Выключить файрвол"),
    ("mm_ufw_enable_body", "ufw will be installed if needed and turned on. SSH port %1$d is allowed first so this session stays open. Ports of your installs must be allowed too.",
     "در صورت نیاز ufw نصب و روشن می‌شود. اول پورت SSH %1$d باز می‌شود تا این اتصال قطع نشود. پورت‌های سرویس‌های نصب‌شده را هم باید باز کنید.",
     "При необходимости ufw будет установлен и включён. Сначала разрешается SSH-порт %1$d, чтобы сессия не оборвалась. Порты установленных сервисов тоже нужно разрешить."),
    ("mm_allow", "Allow", "اجازه", "Разрешить"),
    ("mm_deny", "Deny", "مسدود", "Запретить"),
    ("mm_open_ports", "Listening ports", "پورت‌های در حال گوش دادن", "Открытые порты"),
    ("mm_services_count", "Running services (%1$d)", "سرویس‌های در حال اجرا (%1$d)", "Запущенные службы (%1$d)"),
    ("mm_restart", "Restart", "راه‌اندازی دوباره", "Перезапуск"),
    ("mm_restart_body", "Restart %1$s?", "‏%1$s دوباره راه‌اندازی شود؟", "Перезапустить %1$s?"),
    ("mm_show_all", "Show all", "نمایش همه", "Показать все"),
    ("mm_show_less", "Show less", "نمایش کمتر", "Свернуть"),
    ("mm_actions", "Actions", "کارها", "Действия"),
    ("mm_update_packages", "Update packages", "به‌روزرسانی بسته‌ها", "Обновить пакеты"),
    ("mm_update_body", "Runs apt update and upgrade (keeps your current config files). It can take several minutes.",
     "دستور apt update و upgrade اجرا می‌شود (فایل‌های تنظیمات فعلی حفظ می‌شوند). ممکن است چند دقیقه طول بکشد.",
     "Выполняет apt update и upgrade (текущие файлы настроек сохраняются). Может занять несколько минут."),
    ("mm_enable_bbr", "Enable BBR", "فعال‌سازی BBR", "Включить BBR"),
    ("mm_bbr_on", "BBR is on", "BBR روشن است", "BBR включён"),
    ("mm_add_swap", "Add swap", "افزودن swap", "Добавить swap"),
    ("mm_swap_on", "Swap is on", "swap فعال است", "Swap включён"),
    ("mm_swap_body", "Size in MB. Useful on servers with 1 GB RAM or less.", "اندازه به مگابایت. برای سرورهای با رم ۱ گیگ یا کمتر مفید است.",
     "Размер в МБ. Полезно на серверах с 1 ГБ ОЗУ и меньше."),
    ("mm_change_ssh_port", "Change SSH port", "تغییر پورت SSH", "Сменить порт SSH"),
    ("mm_ssh_port_body", "SSH first listens on both ports, the phone signs in on the new one, and only then the old port is closed. If the new sign-in fails, nothing changes. Open the new port in your cloud provider's firewall first.",
     "SSH ابتدا روی هر دو پورت گوش می‌دهد، گوشی با پورت جدید وارد می‌شود و فقط بعد از آن پورت قدیمی بسته می‌شود. اگر ورود با پورت جدید نشود، چیزی تغییر نمی‌کند. قبل از آن پورت جدید را در فایروال ارائه‌دهندهٔ سرور باز کنید.",
     "Сначала SSH слушает оба порта, телефон входит по новому, и только потом старый порт закрывается. Если вход не удался, ничего не меняется. Сначала откройте новый порт в файрволе провайдера."),
    ("mm_use_key_login", "Key login", "ورود با کلید", "Вход по ключу"),
    ("mm_key_login_body", "Creates an Ed25519 key on this phone, adds it to the server and checks a key sign-in. Only then does the phone stop using the password.",
     "یک کلید Ed25519 روی همین گوشی ساخته، به سرور اضافه و ورود با آن بررسی می‌شود. فقط پس از آن گوشی دیگر از رمز استفاده نمی‌کند.",
     "Создаёт ключ Ed25519 на телефоне, добавляет его на сервер и проверяет вход по ключу. Только после этого телефон перестаёт использовать пароль."),
    ("mm_live_logs", "Live logs", "لاگ زنده", "Журнал в реальном времени"),
    ("mm_terminal", "Terminal", "ترمینال", "Терминал"),
    ("mm_reboot", "Reboot", "راه‌اندازی دوباره سرور", "Перезагрузка"),
    ("mm_reboot_body", "Reboot the server now? Services stop for about a minute.", "سرور همین حالا دوباره راه‌اندازی شود؟ سرویس‌ها حدود یک دقیقه قطع می‌شوند.",
     "Перезагрузить сервер сейчас? Службы остановятся примерно на минуту."),
    ("mm_output", "Output", "خروجی", "Вывод"),
    ("mm_logs_unit_hint", "Service (empty = whole system)", "سرویس (خالی = کل سیستم)", "Служба (пусто = вся система)"),
    ("mm_follow", "Follow", "دنبال کردن", "Следить"),
    ("mm_last_200", "Last 200 lines", "۲۰۰ خط آخر", "Последние 200 строк"),
    ("mm_reconnect", "Reconnect", "اتصال دوباره", "Переподключить"),
    ("mm_terminal_hint", "Command", "فرمان", "Команда"),
    # View model messages
    ("mm_busy_reading_key", "Reading the server\u2019s SSH key…", "در حال خواندن کلید SSH سرور…", "Читаю SSH-ключ сервера…"),
    ("mm_busy_signing_in", "Signing in…", "در حال ورود…", "Вход…"),
    ("mm_busy_adding_key", "Adding the phone\u2019s key…", "در حال افزودن کلید گوشی…", "Добавляю ключ телефона…"),
    ("mm_busy_rebooting", "Rebooting…", "در حال راه‌اندازی دوباره…", "Перезагрузка…"),
    ("mm_busy_ssh_port", "Changing the SSH port…", "در حال تغییر پورت SSH…", "Меняю порт SSH…"),
    ("mm_msg_saved", "Saved. Signed in to %1$s.", "ذخیره شد. ورود به %1$s انجام شد.", "Сохранено. Вход в %1$s выполнен."),
    ("mm_msg_key_login", "Key login works. The phone now signs in with its key.", "ورود با کلید کار می‌کند. گوشی از این پس با کلید وارد می‌شود.",
     "Вход по ключу работает. Теперь телефон входит по ключу."),
    ("mm_msg_rebooting", "The server is rebooting. Refresh in a minute.", "سرور در حال راه‌اندازی دوباره است. یک دقیقه بعد به‌روزرسانی کنید.",
     "Сервер перезагружается. Обновите через минуту."),
    ("mm_msg_ssh_port", "SSH now uses port %1$d.", "SSH اکنون از پورت %1$d استفاده می‌کند.", "SSH теперь на порту %1$d."),
    ("mm_log_ssh_verify", "Signing in again on port %1$d…", "ورود دوباره روی پورت %1$d…", "Повторный вход на порт %1$d…"),
    ("mm_log_ssh_undo", "Sign-in on port %1$d failed; undoing", "ورود روی پورت %1$d نشد؛ بازگردانی", "Вход на порт %1$d не удался; отмена"),
    ("mm_err_not_found", "Server not found", "سرور پیدا نشد", "Сервер не найден"),
    ("mm_err_key_rejected", "The server did not accept the key", "سرور کلید را نپذیرفت", "Сервер не принял ключ"),
    ("mm_err_key_login_failed", "Key sign-in did not work; password login is kept", "ورود با کلید کار نکرد؛ ورود با رمز حفظ شد",
     "Вход по ключу не сработал; вход по паролю сохранён"),
    ("mm_err_ssh_stage", "SSH could not open port %1$d; nothing else changed", "SSH نتوانست پورت %1$d را باز کند؛ چیز دیگری تغییر نکرد",
     "SSH не смог открыть порт %1$d; больше ничего не изменилось"),
    ("mm_err_ssh_verify", "Could not sign in on port %1$d (a cloud firewall may block it). SSH stays on %2$d.",
     "ورود روی پورت %1$d ممکن نشد (شاید فایروال ارائه‌دهنده آن را بسته باشد). SSH روی %2$d می‌ماند.",
     "Не удалось войти на порт %1$d (возможно, его блокирует файрвол провайдера). SSH остаётся на %2$d."),
    ("mm_err_ssh_finalize", "SSH listens on both %1$d and %2$d; closing the old port failed", "SSH روی هر دو پورت %1$d و %2$d گوش می‌دهد؛ بستن پورت قدیمی نشد",
     "SSH слушает порты %1$d и %2$d; закрыть старый порт не удалось"),
    ("mm_err_action_failed", "%1$s failed (exit %2$d)", "%1$s ناموفق بود (کد %2$d)", "%1$s: ошибка (код %2$d)"),
    ("mm_err_host_key_changed", "This server\u2019s SSH key changed since you trusted it. Nothing was sent.",
     "کلید SSH این سرور از زمان تأیید شما تغییر کرده است. چیزی ارسال نشد.",
     "SSH-ключ этого сервера изменился после подтверждения. Ничего не отправлено."),
    ("mm_err_auth_password", "Sign-in failed: wrong user name or password, or password login is off.",
     "ورود ناموفق: نام کاربری یا رمز اشتباه است یا ورود با رمز خاموش است.",
     "Вход не удался: неверный логин или пароль, либо вход по паролю отключён."),
    ("mm_err_auth_key", "The server refused this key.", "سرور این کلید را نپذیرفت.", "Сервер отклонил этот ключ."),
    ("mm_err_timeout", "The server did not answer on port %1$d. Check the address, the SSH port and the cloud firewall.",
     "سرور روی پورت %1$d پاسخ نداد. آدرس، پورت SSH و فایروال ارائه‌دهنده را بررسی کنید.",
     "Сервер не ответил на порту %1$d. Проверьте адрес, порт SSH и файрвол провайдера."),
    ("mm_err_refused", "Port %1$d refused the connection. Is SSH running on that port?", "پورت %1$d اتصال را رد کرد. آیا SSH روی این پورت فعال است؟",
     "Порт %1$d отклонил соединение. SSH работает на этом порту?"),
    ("mm_err_unknown_host", "The server name could not be found.", "نام سرور پیدا نشد.", "Имя сервера не найдено."),
    ("mm_err_no_host_key", "No SSH answer on port %1$d. Check the address, the port and the firewall.",
     "پاسخ SSH روی پورت %1$d نیامد. آدرس، پورت و فایروال را بررسی کنید.",
     "Нет ответа SSH на порту %1$d. Проверьте адрес, порт и файрвол."),
]

EXTRA_FILES = os.path.join(os.path.dirname(__file__), "mm_strings_extra.py")


def escape(text: str) -> str:
    out = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    out = out.replace("'", "\\'").replace('"', '\\"')
    if out.startswith("@") or out.startswith("?"):
        out = "\\" + out
    return out


def main() -> int:
    rows = list(STRINGS)
    if os.path.exists(EXTRA_FILES):
        ns: dict = {}
        exec(open(EXTRA_FILES, encoding="utf-8").read(), ns)
        rows += ns["STRINGS"]
    keys = [r[0] for r in rows]
    dupes = {k for k in keys if keys.count(k) > 1}
    if dupes:
        print("duplicate keys:", dupes)
        return 1
    root = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "res")
    for folder, col in (("values", 1), ("values-fa", 2), ("values-ru", 3)):
        lines = ['<?xml version="1.0" encoding="utf-8"?>',
                 "<!-- Maximus Manager. Generated by tools/mm_strings.py; edit the table there. -->",
                 "<resources>"]
        for row in rows:
            lines.append(f'    <string name="{row[0]}">{escape(row[col])}</string>')
        lines.append("</resources>")
        with open(os.path.join(root, folder, "strings_manager.xml"), "w", encoding="utf-8") as f:
            f.write("\n".join(lines) + "\n")
    print(f"{len(rows)} strings written")
    return 0


if __name__ == "__main__":
    sys.exit(main())
