# تطبيق أندرويد — أعمال المصنع (`Plante-work`)

تطبيق أندرويد هجين (**أون لاين + أوف لاين**) يضم آليتين للتحديث المستمر:
1. **تحديث تلقائي للواجهة والمحتوى (OTA)** من `index.html` في الخلفية بدون إعادة تثبيت التطبيق.
2. **تحديث مباشر لإصدارات الـ APK الكبرى** عبر `version.json`: عندما يصدر إصدار أندرويد جديد (`versionCode` أعلى)، يعرض التطبيق للمستخدم نافذة تحتوي على ملاحظات الإصدار وزر **`تحميل وتثبيت الآن`** لتنزيل الـ APK وتثبيته مباشرة فوق النسخة القديمة **بدون حذف التطبيق أو فقدان البيانات**.

## قاعدة مهمة للتحديث بدون حذف النسخة القديمة
لضمان قبول أندرويد للتحديث فوق التطبيق الحالي بدون إلغاء تثبيت:
- نفس `applicationId`: `com.idel93.plantework`
- رقم `versionCode` أعلى من الإصدار السابق
- **نفس مفتاح التوقيع (`plante-work-release.jks`)** — احفظ نسخة احتياطية آمنة منه دائماً.

## ربط Cloudflare Pages مع إخفاء السورس على GitHub (Private)
1. ارفع المشروع على GitHub واجعل المستودع **Private**.
2. في Cloudflare Dashboard → **Workers & Pages** → **Create** → **Pages** → **Connect to Git** واختر مستودع `idel93/Plante-work`.
3. استخدم الإعدادات التالية **لحماية كود الأندرويد من الظهور على الموقع العام**:
   - **Framework preset**: `None`
   - **Build command**:
     ```bash
     mkdir -p dist && cp index.html manifest.json sw.js icon-192.png icon-512.png version.json dist/
     ```
   - **Build output directory**: `dist`
4. بعد النشر، غيّر القيمتين `APP_BASE_HOST` و `APP_BASE_PATH` في `android/app/build.gradle` إلى رابط Cloudflare Pages الجديد (مثلاً `"plante-work.pages.dev"` و `"/"`) ثم أعد بناء الـ APK.

## إطلاق إصدار APK جديد للمستخدمين
1. ارفع `versionCode` و `versionName` في `android/app/build.gradle`.
2. ابنِ الـ APK بنفس مفتاح التوقيع:
   ```bash
   cd android
   gradle assembleRelease
   ```
3. ارفع الـ APK على رابط HTTPS مباشر (مثل GitHub Releases أو Cloudflare R2 / أي استضافة مباشرة).
4. حدّث ملف `version.json` في جذر المستودع برقم `versionCode` الجديد ورابط `apkUrl` المباشر.

عند فتح أي مستخدم للتطبيق أثناء وجود إنترنت، ستظهر له فوراً نافذة **يتوفر إصدار جديد** لتحميله وتثبيته مباشرة فوق القديم.
