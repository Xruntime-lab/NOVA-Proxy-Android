<div align="center">

<img src="docs/assets/icon.webp" alt="آیکون Nova Proxy" width="84" height="84" />

# Nova Proxy for Android

**پروکسی محلی MTProto WebSocket برای تلگرام، نوشته‌شده با Kotlin خالص (حدود 1.9 مگابایت)**<br />
بدون اشغال اسلات VPN، بدون نیاز به روت، بدون سرور پروکسی شخص ثالث. سازگار کامل با پروتکل MTProto WebSocket.

<p>
  <a href="README.ru.md">🇷🇺 Русский</a> &nbsp;·&nbsp; <a href="README.md">🇬🇧 English</a> &nbsp;·&nbsp; <strong>🇮🇷 فارسی</strong> &nbsp;·&nbsp; <a href="README.ar.md">🇸🇦 العربية</a>
</p>

<p>
  <a href="https://github.com/Xruntime-lab/NOVA-proxy-android/releases/latest"><img src="https://img.shields.io/github/v/release/Xruntime-lab/NOVA-proxy-android?style=flat-square&amp;label=release&amp;color=2356C8" alt="آخرین نسخه" /></a>
  <a href="https://github.com/Xruntime-lab/NOVA-proxy-android/releases"><img src="https://img.shields.io/github/downloads/Xruntime-lab/NOVA-proxy-android/total?style=flat-square&amp;label=downloads&amp;color=16A34A" alt="تعداد دانلودها" /></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-334155?style=flat-square" alt="اندروید 8.0 به بالا" />
  <a href="LICENSE"><img src="https://img.shields.io/github/license/Xruntime-lab/NOVA-proxy-android?style=flat-square&amp;color=475569" alt="مجوز MIT" /></a>
</p>

<p>
  <a href="https://github.com/Xruntime-lab/NOVA-proxy-android/releases/latest"><img src="https://img.shields.io/badge/Download_APK-2356C8?style=for-the-badge&amp;logo=android&amp;logoColor=white" alt="دانلود APK" /></a>
  &nbsp;
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.novaproxy.android%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FXruntime-lab%2FNOVA-proxy-android%22%2C%22author%22%3A%22Xruntime-lab%22%2C%22name%22%3A%22Nova%20Proxy%22%7D"><img src="https://img.shields.io/badge/Add_to_Obtainium-16A34A?style=for-the-badge" alt="افزودن به Obtainium" /></a>
</p>

</div>

## تصاویر

<table>
  <tr>
    <td align="center" width="25%">
      <img src="docs/screenshots/simple-dark.png" alt="حالت ساده — تم تیره" width="240" /><br />
      <sub><b>حالت ساده</b> · :80 خودکار و بررسی مسیر</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/pro-dark.png" alt="حالت حرفه‌ای — آمار زنده و مسیریابی" width="240" /><br />
      <sub><b>حالت حرفه‌ای</b> · آمار زنده و مسیریابی</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/telegram-proxy.png" alt="تلگرام — پروکسی متصل شد" width="240" /><br />
      <sub><b>تلگرام</b> · پروکسی متصل شد</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/proxy-details.png" alt="جزئیات پروکسی — تنظیمات MTProto در تلگرام" width="240" /><br />
      <sub><b>جزئیات پروکسی</b> · تنظیمات MTProto</sub>
    </td>
  </tr>
</table>

## ویژگی‌های مهم

- **APK یونیورسال Kotlin خالص با حجم حدود 1.9 مگابایت** — بدون ران‌تایم‌های سنگین Rust/Python/Go و بدون سردرگمی ABI. روی اندروید 8.0 به بالا (API 26+) اجرا می‌شود.
- **تغییر خودکار سریع به پورت 80 (حدود 750 میلی‌ثانیه)** — وقتی TLS روی پورت `443` مسدود است، پروکسی به‌صورت خودکار مسابقه می‌دهد و به HTTP ساده روی `:80` سوئیچ می‌کند (هم برای Cloudflare Proxy و هم برای CF Workerهای شخصی)، در حالی که رمزگذاری سرتاسری MTProto تلگرام حفظ می‌شود.
- **سازگاری کامل با پروتکل MTProto WebSocket** — استخرهای WebSocket مستقیم به دیتاسنتر با SNI پوششی قابل تنظیم، Cloudflare Proxy با دامنه‌های کش‌شده با به‌روزرسانی خودکار و بالانس بار بر اساس تأخیر EWMA، مالتی‌پلکس HTTP/2 برای رسانه، Cloudflare Workerهای شخصی با کنترل cooldown و سهمیه، DoH داخلی (`1.1.1.1` / `8.8.8.8` / `9.9.9.9`)، Happy Eyeballs، IP تمیز Cloudflare و Fake TLS (رمز `ee` با `X25519MLKEM768` و محافظت در برابر replay-probe).
- **100٪ متن‌باز، بدون هیچ ردیابی** — بدون تبلیغات، بدون آنالیتیکس، بدون Google Play Services، بدون `REQUEST_INSTALL_PACKAGES`. نسخه‌های APK به‌صورت عمومی در [GitHub Actions](.github/workflows/build.yml) با `SHA256SUMS.txt` ساخته می‌شوند.

## شروع سریع

1. فایل `nova-proxy-android-*.apk` را از [آخرین نسخه](https://github.com/Xruntime-lab/NOVA-proxy-android/releases/latest) دانلود و نصب کنید (به‌روزرسانی‌ها بدون از دست رفتن تنظیمات، در جای خود نصب می‌شوند).
2. برنامه را باز کنید و دکمه پاور را بزنید تا پروکسی محلی اجرا شود.
3. روی **باز کردن در تلگرام** بزنید (از تلگرام رسمی، AyuGram، NekoGram، Plus Messenger و سایر کلاینت‌های سازگار پشتیبانی می‌کند).
4. اگر TLS روی `:443` در شبکه شما مسدود است، پروکسی ظرف حدود 1 ثانیه به **`CF :80 (خودکار)`** سوئیچ می‌کند. می‌توانید **پورت جایگزین 80** را به‌صورت دستی فعال کنید یا از صفحه اصلی **بررسی مسیر** را اجرا کنید.

> [!TIP]
> برای اینکه اندروید وقتی صفحه خاموش است سرویس پس‌زمینه را متوقف نکند، از دکمه سریع بهینه‌سازی باتری در صفحه اصلی استفاده کنید.

## نحوه کار

```text
Telegram (Android) ──► Local MTProto (127.0.0.1:1443) ──► WebSocket / HTTP :80 (Direct or Cloudflare) ──► Telegram DC
```

پروکسی کاملاً روی دستگاه شما اجرا می‌شود، از اسلات VPN اندروید استفاده نمی‌کند و به ترافیک سایر برنامه‌ها کاری ندارد.

## امنیت و حریم خصوصی

- **فقط localhost به‌صورت پیش‌فرض:** فقط روی `127.0.0.1:1443` گوش می‌دهد؛ تغییر به `0.0.0.0` هشدار صریح نشان می‌دهد.
- **وابستگی‌های حداقلی متن‌باز:** فقط AndroidX، Kotlin Coroutines و OkHttp ([app/build.gradle.kts](app/build.gradle.kts))؛ `dependenciesInfo` برای تأیید قابل تکرار IzzyOnDroid / F-Droid غیرفعال است.
- **بهداشت رمز:** `allowBackup="false"`، رمزها و دامنه‌های شخصی از لاگ‌ها و `logcat` حذف می‌شوند و لینک‌های پروکسی در کلیپ‌بورد از اندروید 13 به بعد حساس علامت‌گذاری می‌شوند.
- **ساخت شفاف:** به [SECURITY.md](SECURITY.md) و [build.yml](.github/workflows/build.yml) مراجعه کنید.

## همه ویژگی‌ها

- **حالت‌های ساده و حرفه‌ای:** صفحه اصلی تمیز با یک لمس، موج توان عملیاتی زنده، نشانگر مسیر فعال و تشخیص تأخیر مسیر، به‌علاوه حالت حرفه‌ای با شمارنده‌های دقیق انتقال، کنترل‌های دقیق شبکه، خروجی/ورودی تنظیمات JSON و لاگ‌های زنده.
- **بهینه‌سازی‌های موتور:** رله AES-CTR بدون کپی، استخرهای از پیش گرم‌شده WebSocket برای Cloudflare، لغو سریع شماره‌گیری هنگام قطع اتصال کلاینت و بارگذاری داغ تنظیمات بدون راه‌اندازی مجدد سوکت محلی.
- **راحتی اندروید:** بازیابی خودکار هنگام تغییر وای‌فای / اینترنت موبایل / VPN، کاشی تنظیمات سریع با وضعیت زنده مسیر، شروع خودکار هنگام بوت، بررسی به‌روزرسانی از گیت‌هاب، تم تیره و روشن + Material You (اندروید 12 به بالا) و رابط کاربری فارسی / عربی / انگلیسی / روسی.

## ساخت از کد منبع

```bash
./gradlew testDebugUnitTest assembleRelease
```

به JDK 17 و Android SDK (API 35) نیاز دارد.

## مجوز

[مجوز MIT](LICENSE). (به [NOTICE](NOTICE) مراجعه کنید).
