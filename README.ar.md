<div align="center">

<img src="docs/assets/icon.webp" alt="Nova Proxy icon" width="84" height="84" />

# Nova Proxy for Android

**بروكسي MTProto WebSocket محلي لـ Telegram مكتوب بلغة Kotlin النقية (~1.9 MB)**<br />
لا حاجة لمنفذ VPN ولا صلاحيات root ولا خوادم بروكسي خارجية. توافق كامل مع بروتوكول MTProto WebSocket.

<p>
  <a href="README.ru.md">🇷🇺 Русский</a> &nbsp;·&nbsp; <a href="README.md">🇬🇧 English</a> &nbsp;·&nbsp; <a href="README.fa.md">🇮🇷 فارسی</a> &nbsp;·&nbsp; <strong>🇸🇦 العربية</strong>
</p>

<p>
  <a href="https://github.com/Xruntime-lab/NOVA-proxy-android/releases/latest"><img src="https://img.shields.io/github/v/release/Xruntime-lab/NOVA-proxy-android?style=flat-square&amp;label=release&amp;color=2356C8" alt="Latest release" /></a>
  <a href="https://github.com/Xruntime-lab/NOVA-proxy-android/releases"><img src="https://img.shields.io/github/downloads/Xruntime-lab/NOVA-proxy-android/total?style=flat-square&amp;label=downloads&amp;color=16A34A" alt="Total downloads" /></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-334155?style=flat-square" alt="Android 8.0+" />
  <a href="LICENSE"><img src="https://img.shields.io/github/license/Xruntime-lab/NOVA-proxy-android?style=flat-square&amp;color=475569" alt="MIT License" /></a>
</p>

<p>
  <a href="https://github.com/Xruntime-lab/NOVA-proxy-android/releases/latest"><img src="https://img.shields.io/badge/Download_APK-2356C8?style=for-the-badge&amp;logo=android&amp;logoColor=white" alt="Download APK" /></a>
  &nbsp;
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.novaproxy.android%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FXruntime-lab%2FNOVA-proxy-android%22%2C%22author%22%3A%22Xruntime-lab%22%2C%22name%22%3A%22Nova%20Proxy%22%7D"><img src="https://img.shields.io/badge/Add_to_Obtainium-16A34A?style=for-the-badge" alt="Add to Obtainium" /></a>
</p>

</div>

## لقطات الشاشة

<table>
  <tr>
    <td align="center" width="25%">
      <img src="docs/screenshots/simple-dark.png" alt="الوضع البسيط — السمة الداكنة" width="240" /><br />
      <sub><b>الوضع البسيط</b> · ‏:80 تلقائي وفحص المسار</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/pro-dark.png" alt="الوضع الاحترافي — إحصاءات حية والتوجيه" width="240" /><br />
      <sub><b>الوضع الاحترافي</b> · إحصاءات حية والتوجيه</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/telegram-proxy.png" alt="تيليجرام — تم توصيل البروكسي" width="240" /><br />
      <sub><b>تيليجرام</b> · تم توصيل البروكسي</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/proxy-details.png" alt="تفاصيل البروكسي — إعدادات MTProto في تيليجرام" width="240" /><br />
      <sub><b>تفاصيل البروكسي</b> · إعدادات MTProto</sub>
    </td>
  </tr>
</table>

## أبرز الميزات

- **ملف APK شامل بحجم ~1.9 MB بلغة Kotlin النقية** — بدون أوقات تشغيل Rust/Python/Go الثقيلة وبدون ارتباك ABI. يعمل على Android 8.0+ (API 26+).
- **تبديل تلقائي سريع إلى المنفذ 80 (`~750 ms`)** — عند حظر TLS على المنفذ `443`، يبدّل البروكسي تلقائيًا إلى HTTP العادي `:80` (لكلٍّ من Cloudflare Proxy وعمال CF المخصصين) مع الحفاظ على تشفير MTProto الشامل لـ Telegram.
- **توافق كامل مع بروتوكول MTProto WebSocket** — تجمعات WebSocket مباشرة لمراكز البيانات مع تمويه SNI قابل للتخصيص، وCloudflare Proxy مع نطاقات مخزنة تُحدَّث تلقائيًا وموازنة زمن استجابة EWMA، وتعدد HTTP/2 للوسائط، وعمال Cloudflare مخصصين مع فترة تهدئة وتتبع الحصة، وDoH مدمج (`1.1.1.1` / `8.8.8.8` / `9.9.9.9`)، وHappy Eyeballs، وعنوان Cloudflare IP نظيف، وFake TLS (مفتاح `ee` مع `X25519MLKEM768` وحماية من إعادة تشغيل الاستكشاف).
- **مفتوح المصدر 100%، بدون أي تتبع** — بدون إعلانات ولا تحليلات ولا خدمات Google Play ولا `REQUEST_INSTALL_PACKAGES`. تُبنى ملفات APK للإصدار علنًا في [GitHub Actions](.github/workflows/build.yml) مع `SHA256SUMS.txt`.

## البدء السريع

1. نزّل وثبّت `nova-proxy-android-*.apk` من [أحدث إصدار](https://github.com/Xruntime-lab/NOVA-proxy-android/releases/latest) (تُثبَّت التحديثات في مكانها دون فقدان الإعدادات).
2. افتح التطبيق واضغط زر التشغيل لبدء البروكسي المحلي.
3. اضغط **فتح في Telegram** (يدعم Telegram الرسمي وAyuGram وNekoGram وPlus Messenger وعملاء متوافقين آخرين).
4. إذا كان TLS `:443` محظورًا على شبكتك، يبدّل البروكسي إلى **`CF :80 (تلقائي)`** خلال ثانية تقريبًا. يمكنك أيضًا تبديل **المنفذ الاحتياطي 80** يدويًا أو تشغيل **فحص المسار** من الشاشة الرئيسية مباشرة.

> [!TIP]
> لمنع Android من إيقاف الخدمة الخلفية عند إطفاء الشاشة، استخدم زر تحسين البطارية السريع في الشاشة الرئيسية.

## كيف يعمل

```text
Telegram (Android) ──► Local MTProto (127.0.0.1:1443) ──► WebSocket / HTTP :80 (Direct or Cloudflare) ──► Telegram DC
```

يعمل البروكسي بالكامل على جهازك، ولا يستخدم منفذ VPN في Android، ولا يمسّ حركة التطبيقات الأخرى.

## الأمان والخصوصية

- **محلي فقط افتراضيًا:** يستمع على `127.0.0.1:1443` فقط؛ والتبديل إلى `0.0.0.0` يُظهر تحذيرًا صريحًا.
- **تبعيات مفتوحة المصدر محدودة:** AndroidX النقي وKotlin Coroutines وOkHttp ([app/build.gradle.kts](app/build.gradle.kts))؛ و`dependenciesInfo` معطّلة للتحقق القابل لإعادة الإنتاج في IzzyOnDroid / F-Droid.
- **نظافة المفاتيح:** `allowBackup="false"`، وتُحجب المفاتيح والنطاقات المخصصة من السجلات و`logcat`، وتُعلَّم روابط البروكسي في الحافظة كحساسة على Android 13+.
- **بناء شفاف:** راجع [SECURITY.md](SECURITY.md) و[build.yml](.github/workflows/build.yml).

## كل الميزات

- **وضعا واجهة بسيط واحترافي:** شاشة رئيسية نظيفة بضغطة واحدة مع موجة إنتاجية حية ومؤشر المسار النشط وتشخيص زمن استجابة المسار المضمّن، إضافة إلى وضع احترافي مع عدادات نقل مفصلة وتحكم دقيق في الشبكة وتصدير/استيراد إعدادات JSON وسجلات حية.
- **تحسينات المحرك:** ترحيل AES-CTR دون نسخ، وتجمعات WebSocket من Cloudflare مُسخّنة مسبقًا، وإلغاء الاتصال المبكر عند انقطاع العميل، وإعدادات تُعاد تحميلها فورًا دون إعادة تشغيل المقبس المحلي.
- **راحة Android:** استرداد تلقائي عند التبديل بين Wi-Fi / البيانات / VPN، وبلاطة إعدادات سريعة مع حالة المسار الحية، وتشغيل تلقائي عند الإقلاع، والتحقق من التحديثات في GitHub، وسمتان داكنة وفاتحة + Material You (Android 12+)، وواجهة بالروسية / الإنجليزية / الفارسية / العربية.

## البناء من المصدر

```bash
./gradlew testDebugUnitTest assembleRelease
```

يتطلب JDK 17 وAndroid SDK (API 35).

## الترخيص

[رخصة MIT](LICENSE). (راجع [NOTICE](NOTICE)).
